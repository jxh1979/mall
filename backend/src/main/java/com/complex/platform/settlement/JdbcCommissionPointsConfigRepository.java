package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.bar.BarCommissionRateConfigPort;
import com.complex.platform.common.api.ApiException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * V340 提成/积分费率配置读取面(P0-D/CFG-01):消灭 {@code BarBillingService} 的 15%/10% 与
 * {@code TicketOrderService} 的「每元 1 分」两处硬编码。
 *
 * <p>范式与 {@link JdbcSettlementBillRepository} 各 finder 逐条对齐:
 * ① 只读<b>正式生效</b>行({@code status='active' AND is_draft=FALSE}),草案永不被引擎读到(编辑期保值);
 * ② 作用域「越具体越优先」——先项目公司、再商户,用 {@code ORDER BY (col IS NOT NULL) DESC} 排序取第一行;
 * ③ 缺配置<b>fail-loud</b>({@link #requireConfigured}),不静默套硬编码默认——这正是本批要根除的东西。
 *
 * <p><b>租户隔离(AC-ISO-1,§4)</b>:两个 finder 的项目/商户维度均用
 * {@code (<scope_col> IS NULL OR <scope_col> = :<scope_col>)} 谓词下沉到 SQL ——
 * 「本作用域的特例行」或「全局默认行(列为 NULL)」二者之一,<b>永不可能读到别的项目/别的商户的特例行</b>。
 * (2026-07-28 修 verify:tenant-isolation F1:原写法为 {@code COALESCE(project_id,'__DEFAULT__') IN (...)}
 * 哨兵比对,语义等价但 ① 机审识别不出 scoped 谓词,② 依赖写面 rejectSentinel 保证「没有真项目 id 叫
 * __DEFAULT__」——一旦哨兵与真实 project_id 撞名,哨兵写法会让该行对<b>所有</b>调用方可见=跨租户读。
 * 现写法不依赖任何哨兵约定,且与本类 merchant_id 谓词同形。)
 *
 * <p>实现 bar 侧声明的端口(依赖倒置):不感知配置表,配置中心单点承接作用域与草案闸。第十八批 CB 段第 397 条撤下积分累计率端口
 * (BSM:822 商户消费积分按业态积分规则计算,该表业务不读)。
 */
// ponytail: 单读取面仓储,无额外抽象;两张表 payload 各异故各写一条显式 SQL(与 JdbcSettlementBillRepository 一致)。
@Repository
public class JdbcCommissionPointsConfigRepository
        implements BarCommissionRateConfigPort {

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public JdbcCommissionPointsConfigRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 卡座提成率(万分比)。种子 __DEFAULT__:sales=1500 / non_sales=1000(= 改造前写死值,零行为改变)。
     * roleType 由调用方给定枚举(sales/non_sales),非用户输入;非法值查不到行 → fail-loud。
     */
    @Override
    public int findCommissionRateBp(String projectId, String merchantId, String roleType) {
        Integer bp = jdbcTemplate.query("""
                SELECT rate_bp FROM effective_bar_commission_rates(CAST(:project_id AS varchar),CAST(:merchant_id AS varchar))
                 WHERE role_type = :role_type
                """, new MapSqlParameterSource()
                .addValue("project_id", projectId)
                .addValue("merchant_id", merchantId)
                .addValue("role_type", roleType),
                rs -> rs.next() ? rs.getInt("rate_bp") : null);
        return requireConfigured(bp, "bar_commission_rate_configs.rate_bp / role_type=" + roleType, projectId);
    }

    /** 1091-R8：结算配置中心展示的平台默认提成率（万分比），连同上下限。 */
    public String describeDefaultCommissionRate(String roleType) {
        String text = jdbcTemplate.query("""
                SELECT c.rate_bp || COALESCE('（下限 ' || c.min_rate_bp || '，上限 ' || c.max_rate_bp || '）', '（上下限未配置）')
                  FROM effective_bar_commission_rates(NULL, NULL) r JOIN bar_commission_rate_configs c ON c.id = r.id
                 WHERE r.role_type = :role_type
                """, new MapSqlParameterSource("role_type", roleType), rs -> rs.next() ? rs.getString(1) : null);
        return requireConfigured(text, "bar_commission_rate_configs.rate_bp / role_type=" + roleType, null);
    }

    @Override
    public int lockedCommissionRateBp(String orderId, String merchantId, String roleType) {
        Integer bp = jdbcTemplate.query("""
                SELECT (commission_rate_snapshot -> CAST(:role_type AS text) ->> 'rate_bp')::int
                  FROM bar_orders WHERE id = :order_id AND merchant_id IS NOT DISTINCT FROM :merchant_id
                """, new MapSqlParameterSource().addValue("order_id", orderId)
                .addValue("merchant_id", merchantId, java.sql.Types.VARCHAR).addValue("role_type", roleType),
                rs -> rs.next() ? rs.getObject(1, Integer.class) : null);
        return requireConfigured(bp, "订单提成费率快照 / role_type=" + roleType, null);
    }

    /**
     * fail-loud:配置缺失(连 V340 的 __DEFAULT__ 种子都没有 = 种子被删/迁移未跑到位)时响亮停,
     * 而非静默回落硬编码常量——回落常量正是本批(P0-D)要根除的东西。正常态两表恒有生效种子,本助手不触发。
     */
    private <T> T requireConfigured(T value, String key, String projectId) {
        if (value == null) {
            throw ApiException.badRequest("SETTLEMENT_CONFIG_MISSING",
                    "结算配置缺失且无默认种子:" + key + (projectId == null ? "" : " / project=" + projectId)
                            + ";请先在结算配置中心配置并转正");
        }
        return value;
    }
}
