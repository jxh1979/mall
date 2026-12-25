package com.complex.platform.merchantexpense;

import com.complex.platform.common.api.PageResponse;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 商户费用归集台账存取（append-only：只 INSERT，不 UPDATE/DELETE）。 */
public interface MerchantExpenseRepository {

    /**
     * 第 1201 条（BSM:1761「跨月退款和调整在当期生成冲正」）：[:from, :to) 退成的退款 r，经收款 p 找到原应收 i，只取自动挂过台账的几种费用。
     * 自动挂接与正式分红单的拦单共用；月窗两边都按综合体营业日。
     */
    String FEE_REFUNDS = """
             FROM finance_refunds r JOIN ar_ap_payments p ON p.id = r.target_id JOIN ar_ap_items i ON i.id = p.ar_ap_item_id
            WHERE r.source_type = 'ar_ap_payment' AND r.status = 'success' AND r.succeeded_at >= :from AND r.succeeded_at < :to
              AND i.direction = 'receivable' AND i.merchant_id IS NOT NULL
              AND i.source_type IN ('energy_fee', 'property_fee', 'contract_property_fee', 'contract_rent', 'turnover_rent', 'parking_credit_cost')""";

    /** 分页查询（筛选参数均可空；null=不过滤）。merchantIds 不为 null 时只取这些商户（空集合取不到，第十八批 DF 段 459-R3）。 */
    PageResponse<MerchantExpenseEntryRecord> listEntries(
            String merchantId, String period, String expenseType, String source, int page, int pageSize,
            java.util.Collection<String> merchantIds);

    /** 期间汇总：period 必填，merchantId 可空（空=全部商户），按商户 + 类型分组合计。 */
    List<MerchantExpenseSummaryRecord> summarize(String period, String merchantId);

    Optional<MerchantExpenseEntryRecord> findById(String id);

    /** 插入一行（ON CONFLICT (id) DO NOTHING 幂等）；返回是否真的新插入。 */
    boolean insertEntry(MerchantExpenseEntryRecord entry);

    /** 785-R1：派驻登记所在的酒吧；登记不存在返回空。 */
    default Optional<String> dispatchMerchantId(String dispatchRecordId) {
        return Optional.empty();
    }

    /**
     * 分红期间关账锁判定：该商户该月份（yyyy-MM）是否被某张非 preview 且 status∈(approved,paid) 的
     * 分红计算单按 [period_start,period_end] 覆盖（季度单覆盖 3 个月）。已关账月禁止再录入/冲销费用。
     */
    boolean isPeriodLocked(String merchantId, String period);

    /** 该月份处于关账（approved/paid 正式单覆盖）状态的商户 id 列表（自动挂接的跳过清单来源）。 */
    List<String> listLockedMerchants(String period);

    // 第 1201 条：以下五项（能耗、两路物业费、租金、停车抵免券成本）都连同当月退成的退款一起挂，每笔退款一行负数，计入各自的行数。

    /** 能耗费自动挂接：ar_ap_items(source_type='energy_fee', 应收) 按期汇入；返回新计入行数。 */
    int attachEnergyFees(String period, String operatorUserId, Instant now);

    /** 物业费自动挂接（账单路径）：property_fee_bills 按期汇入；返回新计入行数。 */
    int attachPropertyFees(String period, String operatorUserId, Instant now);

    /** 物业费自动挂接（合同计费路径）：ar_ap_items(source_type='contract_property_fee', 应收) 按期汇入；返回新计入行数。 */
    int attachContractPropertyFees(String period, String operatorUserId, Instant now);

    /** 租金自动挂接：ar_ap_items receivable 且 source_type ∈ (contract_rent, turnover_rent)，按 accounting_period 归期。 */
    int attachContractRent(String period, String operatorUserId, Instant now);

    /** 第 1112 条：停车抵免券成本自动挂接：ar_ap_items(source_type='parking_credit_cost', 应收) 按期汇入 other；返回新计入行数。 */
    int attachParkingCredit(String period, String operatorUserId, Instant now);

    /**
     * 人工成本自动挂接（210-R1）：该月已定格、发放主体就是酒吧经营主体的本店员工工资单（税前应发去掉小费与服务费），
     * 与派驻、营销人员提成拨付应付（作废冲回应收取负）按期汇入 labor；返回新计入行数。
     */
    int attachPayrollLabor(String period, String operatorUserId, Instant now);

    /** 金额漂移报告：该期每个已挂接源的台账净额（原行+冲销行合计）对上游单据当前金额，不一致的清单。 */
    List<MerchantExpenseDriftRecord> listAutoDrift(String period);
}
