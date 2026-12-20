package com.complex.platform.finance;

// 文件版本：V0.01

import com.complex.platform.common.Hashing;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.InternalPayDayFixtures;
import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 项目级商户费用与抽成出账测试规则。只供测试，生产无默认费率或日期。 */
public final class MerchantFeeScheduleFixture {
    private MerchantFeeScheduleFixture() {}

    public static void seed(JdbcTemplate jdbc, String project) {
        for (String route : java.util.List.of("merchant_fee", "turnover_rent")) {
            jdbc.update("""
                    INSERT INTO internal_pay_day_rules(id,kind,route,project_id,statement_day,min_statement_day,max_statement_day,
                            pay_slot,effective_from,status,reason,submitted_by,decided_by,decided_at)
                    VALUES(?,'route',?,?,3,2,7,3,DATE '2000-01-01','approved','项目费用出账排期回归','fixture-finance','fixture-approver',now())
                    ON CONFLICT (id) DO NOTHING
                    """, "fee_" + Hashing.idempotencyCode(project + "|" + route), route, project);
        }
        LocalDate today = LocalDate.now(LocalZone.ID);
        InternalPayDayFixtures.allWorking(jdbc, today.minusDays(10), today.plusDays(150));
    }
}
