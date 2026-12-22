package com.complex.platform.support;

// 文件版本：V0.01

import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerStoredValueTransactionRecord;
import com.complex.platform.customer.StoredValueTopupBatchRecord;
import java.time.Instant;
import java.util.UUID;

/**
 * 第十八批 EC 段第 467 条：直接造出来的商户卡补一笔充值流水与同编号的充值批次。退款规则由写批次那条语句抄自发卡商户当时的规则，所以先设规则再调本方法。
 */
public final class StoredValueBatchFixture {

    private StoredValueBatchFixture() {
    }

    /** 返回批次编号（＝充值流水编号）；不改卡余额。 */
    public static String topup(CustomerRepository customers, String accountId, String customerId, String projectId, long principalCent) {
        String id = "svtxn_" + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();
        customers.saveStoredValueTransaction(new CustomerStoredValueTransactionRecord(id, accountId, customerId, "topup", principalCent,
                principalCent, null, "柜台充值", "svfix_" + id, now, now, principalCent, 0L));
        customers.saveStoredValueTopupBatch(new StoredValueTopupBatchRecord(id, accountId, customerId, projectId, "cash", 0, null, null,
                principalCent, principalCent, now));
        return id;
    }
}
