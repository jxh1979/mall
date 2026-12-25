package com.complex.platform.governance;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第 1117 条 1117-R2（PGM:498「所有调整一律只对生效时间之后的业务有效，不追溯改变历史合同、订单、票据和结算快照」；ENUM:195「业态用于确定经营域、主管公司和
 * 域内结算规则」；规矩 39）：改商户档案的业态、主管公司时的闸。各月分账、收入、开票、通路费口径都现取商户当前业态，记过账再改业态就把以前各月一起改掉，
 * 所以最高权限也先拦；主管公司在核销那一刻已记进流水，换人不动历史，缺的只是批准，最高权限本人直接生效。
 */
@Component
public class MerchantFormatGate {

    /** 按业态记过账：核销流水、酒吧账单、游乐项目、收银回流订单、抽成租金、对本店的应付（押金退补与业态无关，除外）。 */
    private static final String BOOKED = """
            SELECT EXISTS (SELECT 1 FROM settlement_transactions WHERE merchant_id = :id OR exclusive_merchant_id = :id)
                OR EXISTS (SELECT 1 FROM bar_bills WHERE bar_id = :id)
                OR EXISTS (SELECT 1 FROM amusement_projects WHERE merchant_id = :id)
                OR EXISTS (SELECT 1 FROM integration_order_syncs WHERE merchant_id = :id AND status = 'synced')
                OR EXISTS (SELECT 1 FROM contract_rent_bills WHERE merchant_id = :id AND turnover_rule_id IS NOT NULL AND voided_at IS NULL)
                OR EXISTS (SELECT 1 FROM ar_ap_items WHERE counterparty_id = :id
                             AND (direction = 'receivable' AND source_type = 'turnover_rent'
                                  OR direction = 'payable' AND source_type NOT IN ('deposit_refund', 'deposit_adjustment')))
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public MerchantFormatGate(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void require(MerchantRecord existing, String merchantType, String supervisingCompanyId, boolean masterAuthority) {
        boolean formatChanged = !merchantType.equals(existing.merchantType());
        boolean companySwitched = existing.supervisingCompanyId() != null
                && !Objects.equals(existing.supervisingCompanyId(), supervisingCompanyId);
        if (!formatChanged && (!companySwitched || masterAuthority)) {
            return;
        }
        if (!Boolean.TRUE.equals(jdbc.queryForObject(BOOKED, Map.of("id", existing.id()), Boolean.class))) {
            return;
        }
        if (formatChanged) {
            throw ApiException.conflict("MERCHANT_FORMAT_CHANGE_LOCKED",
                    "这家店已经有流水或游乐项目，改业态会把以前各月的账一起改掉；只对以后生效的业态变更还没上线，现在先不能改");
        }
        throw ApiException.conflict("MERCHANT_SUPERVISING_COMPANY_CHANGE_REQUIRES_REVIEW", "换主管公司须经公司主体与权责变更审核");
    }
}
