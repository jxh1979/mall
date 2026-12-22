package com.complex.platform.contract;

// 文件版本：V0.06

/**
 * CG-09 铺位租赁状态推导共用 SQL 片段（PGM「合同运营细则」：「铺位租赁状态随意向与合同自动联动并在平面图着色（洽谈中、已租、即将到期等），
 * 退租结算完成即转空置，不可租人工标注」；BSM「铺位看板」/ ENUM「铺位租赁状态」：「空置、洽谈中、已租、即将到期、已退租、不可租」）。
 * 铺位看板（{@code JdbcContractRepository.listSpaceRentalRaw}）与经营看板出租率/空置明细
 * （{@code JdbcAnalyticsRepository.occupancyAreas} / {@code listVacantSpaces}）共用同一片段，保证同一口径（BSM「出租」）。
 *
 * <p>推导顺序：不可租（人工 {@code spaces.status=unavailable}）&gt; 已退租 &gt; 已租/即将到期 &gt; 洽谈中 &gt; 空置。
 * 以该铺「最近一份已进入租期的合同」为准（{@code contract_spaces} 绑定、排除起草/待确认/待生效及生效日在 as_of 之后的合同，
 * 按 effective_date、created_at 取最新一份）：
 * <ul>
 *   <li>已退租：该合同存在落账前的退租结算单（{@code contract_settlements.status ∈ 待结算/有争议/有争议，诉讼仲裁}，含 move_out / expiry /
 *       early_termination 三种触发，不论合同是否仍 effective），或该合同已不在生效租期内（expired / terminated / 过期未扫）而没有已落账的结算单；</li>
 *   <li>已租：该合同 effective 且 as_of 未过 expiry_date 且无未结清结算单（即将到期按铺位所在综合体自己的着色分类（没有则平台默认）在铺位看板查询内判定）；</li>
 *   <li>洽谈中：铺位有还在谈的招商意向（{@link #IN_NEGOTIATION}，第十八批 DV 段 582-R1）——线索未签约、未流失、未搁置，且意向还没起草合同，
 *       或起草的合同还在起草或审批中（含驳回退回起草）；起草了合同的以合同绑的铺位为准；审批全部通过起不算；</li>
 *   <li>空置：结算单已落账（押金抵扣中/欠费追缴中/已结清——第三轮控制席约定「铺位转空置……保持在终审落账时，不随新状态推迟」）或从未绑约；
 *       只有已签约未生效合同的铺位不算已退租。</li>
 * </ul>
 * 已签约未交付的铺位另带「已签待交」标注（{@link #SIGNED_PENDING_LATERAL}，第十八批 CE 段 403-R1），不改上述六态。
 * 铺位看板只出商铺与摊位（第十八批 DB 段 438-R1）；经营看板空置面积与空置明细不含已签待交铺位（437-R1）。
 */
public final class SpaceRentalDerivationSql {

    private SpaceRentalDerivationSql() {
    }

    /**
     * LATERAL 子查询体：铺位别名 s 的最近一份已进入租期的合同及其退租结算单状态；参数 :as_of。
     * 用法：{@code LEFT JOIN LATERAL (<本片段>) l ON true}（不用 CTE：租户隔离扫描把 CTE 名当作未登记的表）。
     */
    public static final String LATEST_CONTRACT_LATERAL = """
            SELECT c.id AS contract_id, c.lifecycle_status, c.effective_date, c.expiry_date,
                   EXISTS (SELECT 1 FROM contract_settlements st
                            WHERE st.contract_id = c.id
                              AND st.status IN ('pending_settlement', 'disputed', 'disputed_litigation')) AS settlement_open,
                   EXISTS (SELECT 1 FROM contract_settlements st
                            WHERE st.contract_id = c.id
                              AND st.status IN ('deposit_offsetting', 'arrears_collecting', 'settled')) AS settlement_settled
              FROM contract_spaces cs JOIN contracts c ON c.id = cs.contract_id
             WHERE cs.space_id = s.id
               AND c.lifecycle_status NOT IN ('drafting', 'pending_confirmation', 'pending_effective')
               AND NOT (c.lifecycle_status = 'effective' AND c.effective_date > :as_of)
             ORDER BY c.effective_date DESC, c.created_at DESC, c.id DESC
             LIMIT 1""";

    /** 已租（含即将到期）：别名 l = 上述 LATERAL 行；参数 :as_of。无合同行时为 NULL（按 false 用）。 */
    public static final String IS_LET = """
            (l.lifecycle_status = 'effective' AND l.expiry_date >= :as_of AND NOT l.settlement_open)""";

    /** 已退租：别名 l；参数 :as_of。无合同行时为 false。 */
    public static final String IS_MOVED_OUT = """
            (l.contract_id IS NOT NULL AND (l.settlement_open
                OR (NOT l.settlement_settled AND NOT (l.lifecycle_status = 'effective' AND l.expiry_date >= :as_of))))""";

    /**
     * 第十八批 DV 段 582-R1「洽谈中」（PGM:540「铺位租赁状态随意向与合同自动联动」；PGM:502「招商线索在已签约前……可转为已流失或已搁置」
     * 「合同审批全部通过、生效后转为已签约」；J437-02「审批全部通过即已签」；JDV-06、08、09、10、12）：铺位有一条还在谈的意向——所属线索没有签约、
     * 流失、搁置，且意向还没起草合同，或起草的合同还在起草或审批中（含驳回退回起草）。审批全部通过起不算（已签待交另由 {@link #SIGNED_PENDING_LATERAL}
     * 标注）；线索上只填意向空间、没建意向的不算；工作台直接起草、没有意向的合同不算；同一线索签下一间（合同生效即线索已签约）后名下其余意向不算；
     * 搁置后恢复跟进的重新算。第 809 条：草稿可以换铺，起草了合同的意向以合同绑的铺位为准，意向上的铺位不回写。布尔表达式，铺位别名 s。
     */
    public static final String IN_NEGOTIATION = """
            (EXISTS (SELECT 1 FROM leasing_intents li
                       JOIN leasing_leads ld ON ld.id = li.lead_id
                      WHERE li.intended_space_id = s.id AND li.contract_id IS NULL
                        AND ld.status NOT IN ('signed', 'lost', 'on_hold'))
             OR EXISTS (SELECT 1 FROM contract_spaces ics
                          JOIN contracts ic ON ic.id = ics.contract_id
                          JOIN leasing_intents li ON li.contract_id = ic.id
                          JOIN leasing_leads ld ON ld.id = li.lead_id
                         WHERE ics.space_id = s.id AND ic.lifecycle_status IN ('drafting', 'pending_confirmation')
                           AND ld.status NOT IN ('signed', 'lost', 'on_hold')))""";

    /**
     * 第十八批 CE 段 403-R1「已签待交」标注（ENUM:259「看板对已签合同但尚未交付的铺位另加「已签待交」标注并关联合同与交付依据，
     * 不新增第七种铺位租赁状态，不混作空置或已交付」；BSM:1829「看板单列「已签待交」标注，展示合同已签约但尚未交付的铺位」；
     * PGM:540「已签约未交付的铺位在看板单独标注「已签待交」，不另增铺位租赁状态」；PGM:502「合同审批全部通过、生效后转为已签约」）。
     * 已签待交＝绑定该铺位、已审批通过待生效，或已生效但未到生效日的合同；交付依据取合同生效日（BSM:1347「交付日（即起租日）」，
     * 本系统租金与免租自生效日起算）。它只是标注，不参与六态推导；多份时取生效日最早的一份。
     * LATERAL 子查询体：铺位别名 s；参数 :as_of。铺位看板用 {@code LEFT JOIN LATERAL (<本片段>) sp ON true}，经营看板用 {@code EXISTS (<本片段>)}。
     */
    public static final String SIGNED_PENDING_LATERAL = """
            SELECT c.id AS contract_id, c.effective_date
              FROM contract_spaces cs JOIN contracts c ON c.id = cs.contract_id
             WHERE cs.space_id = s.id
               AND (c.lifecycle_status = 'pending_effective'
                    OR (c.lifecycle_status = 'effective' AND c.effective_date > :as_of))
             ORDER BY c.effective_date, c.id
             LIMIT 1""";
}
