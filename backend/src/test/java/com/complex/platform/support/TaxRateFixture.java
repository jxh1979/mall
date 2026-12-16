package com.complex.platform.support;

// 文件版本：V0.01

import com.complex.platform.finance.EntityTaxService;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第十八批 DS 段第 697、698 条 698-R3（UD-07 研发阶段无存量；测试按真实配置造数）：V863 停用主体税率出厂种子、分红代扣出厂版本舍入方式留空后，
 * 既有用例的前提夹具。platformDefaults 只在随测试事务回滚的类里用（不开测试事务的类自己删 stc_fx_*）。
 * <ul>
 *   <li>{@link #platformDefaults}：直插已生效的平台默认税率版本（编号 stc_fx_*，生效日为空、四舍五入）——原 10 行按原数值照插，原金额断言不变；其余收入类型的
 *       增值税、文化事业建设费，全部收入类型的附加税，以及全部收入的企业所得税，插「没有这笔费用」（记 0，与停用前一致）。演出票文建费沿用保留的 stc_show_cf。
 *       各用例自己配的主体特例版本优先，不受影响。</li>
 *   <li>{@link #dividendRounding}：给分红代扣出厂版本 dtrv_factory 填舍入方式（null 即还原为没填）。</li>
 * </ul>
 */
public final class TaxRateFixture {

    /** V223 出厂预填、V863 停用的 10 行：收入类型＋税种 → 比例（都「有这笔费用」）。 */
    private static final Map<String, Integer> SEEDED = Map.of("ticket:vat", 600, "ticket:cultural_fee", 300, "spv_service:vat", 600,
            "nonstd_service:vat", 600, "nonstd_service:cultural_fee", 300, "catering:vat", 600, "game:vat", 600, "game:cultural_fee", 300,
            "show:vat", 600, "rent:vat", 900);

    private TaxRateFixture() {
    }

    public static void platformDefaults(JdbcTemplate jdbc) {
        for (String income : EntityTaxService.INCOME_LABELS.keySet()) {
            if ("all".equals(income)) {
                continue;
            }
            for (String tax : List.of("vat", "cultural_fee", "surcharge")) {
                Integer bps = SEEDED.get(income + ":" + tax);
                insert(jdbc, income, tax, bps != null, bps == null ? 0 : bps);
            }
        }
        insert(jdbc, "all", "corporate_income", false, 0);
    }

    public static void dividendRounding(JdbcTemplate jdbc, String mode) {
        jdbc.update("UPDATE dividend_tax_rate_versions SET rounding_mode = ? WHERE id = 'dtrv_factory'", mode);
    }

    /** 冲突即跳过（同编号已插，或同收入类型同税种已有生效日为空的平台默认版本，如保留的 stc_show_cf）。 */
    private static void insert(JdbcTemplate jdbc, String income, String tax, boolean applicable, int bps) {
        jdbc.update("INSERT INTO settlement_tax_configs (id, business_entity_id, income_type, tax_type, applicable, rate_bps, rounding_mode, effective_from,"
                + " status, is_draft, reason, updated_at) VALUES (?, NULL, ?, ?, ?, ?, 'HALF_UP', NULL, 'active', FALSE, '测试夹具：平台默认税率版本', now())"
                + " ON CONFLICT DO NOTHING", "stc_fx_" + income + "_" + tax, income, tax, applicable, bps);
    }
}
