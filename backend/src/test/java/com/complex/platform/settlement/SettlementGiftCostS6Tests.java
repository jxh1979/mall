package com.complex.platform.settlement;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.ticketing.SettlementSettledEvent;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * S6「赠送权益预估成本(G 层)·预扣两模式」验收(V372/V373)。
 *
 * <p>业务口径(business-system-map §「通票收入分账全流程」:739 / §「综合／联合通票收入分账」:742 /
 * §「免费权益的成本承担」:737):通票的钱先扣渠道抽成,<b>再扣赠送权益预估成本(归娱乐平台公司)</b>,
 * 再扣门票综合服务费,剩余进可分配池——预扣金额按票种配置,<b>按件计</b>＝票面各权益数量 × 内部结算价之和,
 * <b>按票计</b>＝该票种赠送部分的售价整额;<b>商户让利型</b>权益平台不承担成本、不进预扣。
 *
 * <p>第十八批 DO 段第 522 条 522-R1(ENUM:52「第三步仅对酒吧份额继续扣减——先扣赠送权益预估成本……池金额在售票时随订单固化」;
 * 追-132「枚举 52 只『对酒吧份额』扣;现在误扣的已登记另改」):预扣只在出票时冻结进池快照、随入场按份计提
 * (PassPoolSnapshotJdbcIntegrationTests、SettlementGiftVarianceS7Tests),核销不再逐笔计提——原「首笔进池核销一次性计提、按件计、
 * 冲正取反复位、增量封顶」四组验的行为整体删除,改为一组「核销不计提」。本类四组断言:
 *
 * <ol>
 *   <li><b>K9 逐分不变(上线安全网)</b>:种子 by_ticket_amount + 整额 0 → G 恒 0 → 结算单整行
 *       {@code SELECT *} 全列比对与改造前(S4 K9 同一组手算数)逐分一致,新列仅 0/归属快照;</li>
 *   <li><b>核销不计提</b>:配了非零规则,核销落的结算事实 G 一律 0、不带规则 id;</li>
 *   <li><b>瀑布 P = R − C − G − F_pool</b>:月结时 G 从酒吧份额扣、进结算单与业态份额行,守恒成立(直插带 G 的事实行);</li>
 *   <li><b>线性取反净零 / 专属不计提 / 无锚点不计提</b>。</li>
 * </ol>
 *
 * <p>非 @Transactional(settleMonth/消费者内部真提交);@AfterEach 按项目/商户/票种清理。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
class SettlementGiftCostS6Tests {

    private static final YearMonth MONTH = YearMonth.of(2013, 5); // 远离今日的确定月
    private static final Instant AT = MONTH.atDay(12).atTime(21, 0).toInstant(ZoneOffset.UTC);

    @Autowired private SettlementSettledConsumer settledConsumer;
    @Autowired private TicketDistributionSettlementService settlementService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<String> projectIds = new ArrayList<>();
    private final List<String> merchants = new ArrayList<>();
    private final List<String> giftConfigIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        com.complex.platform.support.TestSecurityActors.asPlatformAdmin();
    }

    @AfterEach
    void cleanup() {
        com.complex.platform.support.TestSecurityActors.clear();
        for (String m : merchants) {
            com.complex.platform.support.AppendOnlyTestBypass.update(jdbcTemplate,
                    "DELETE FROM settlement_transactions WHERE merchant_id = ?", m);
        }
        for (String pid : projectIds) {
            com.complex.platform.support.AppendOnlyTestBypass.update(jdbcTemplate,
                    "DELETE FROM settlement_transactions WHERE project_id = ?", pid);
            com.complex.platform.support.AppendOnlyTestBypass.updateOnTable(jdbcTemplate,
                    "pass_gift_cost_variance_ledger", "trg_append_only_ud",
                    "DELETE FROM pass_gift_cost_variance_ledger WHERE project_id = ?", pid);
            jdbcTemplate.update(
                    "DELETE FROM settlement_items WHERE bill_id IN (SELECT id FROM settlement_bills WHERE project_id = ?)",
                    pid);
            jdbcTemplate.update(
                    "DELETE FROM settlement_bill_format_shares WHERE bill_id IN (SELECT id FROM settlement_bills WHERE project_id = ?)",
                    pid);
            jdbcTemplate.update("DELETE FROM settlement_bills WHERE project_id = ?", pid);
            jdbcTemplate.update("DELETE FROM ticket_distribution_rank_tiers WHERE project_id = ?", pid);
        }
        for (String id : giftConfigIds) {
            jdbcTemplate.update("DELETE FROM pass_gift_cost_configs WHERE id = ?", id);
        }
        projectIds.clear();
        merchants.clear();
        giftConfigIds.clear();
    }

    // ───────────────── ① K9 逐分不变:种子 by_ticket_amount + 0 → G 恒 0,整行全列一致 ─────────────────

    /**
     * <b>K9</b>:不配任何项目级 G 规则(命中 V373 全局种子 pgc_default = by_ticket_amount + 整额 0)时,
     * 复算 S4 K9 同一组数(4 家酒吧、收入 150000、费 2000bps):结算单<b>每一列</b>与改造前手算值逐分一致,
     * S6 新列只多出 G=0 与归属快照;酒吧业态份额行 G=0、净份额不变。
     */
    @Test
    void k9_defaultSeedZero_everyBillColumnMatchesPreS6Figures() {
        String pid = newProject();
        seedVerified(pid, "bar1", 20, 8, 60000L, 12000L, 0L);
        seedVerified(pid, "bar2", 15, 6, 40000L, 8000L, 0L);
        seedVerified(pid, "bar3", 10, 4, 30000L, 6000L, 0L);
        seedVerified(pid, "bar4", 5, 2, 20000L, 4000L, 0L);

        String billId = settlementService.settleMonth(pid, MONTH);

        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("id", billId);
        expected.put("project_id", pid);
        expected.put("period_start", java.sql.Date.valueOf(MONTH.atDay(1)));
        expected.put("period_end", java.sql.Date.valueOf(MONTH.atEndOfMonth()));
        expected.put("ticket_revenue_cent", 150000L);
        expected.put("channel_fee_cent", 0L);
        expected.put("route_fee_cent", 0L);           // 第十八批第 3 条 V555 通路费列（无付款固化行 → 0）
        expected.put("comp_service_fee_pooled_cent", 30000L);
        expected.put("available_pool_cent", 120000L);   // 无池快照:酒吧净份额 120000 按 ENUM L52 末句整笔单列未分配池余额
        expected.put("distributed_cent", 0L);
        expected.put("comp_service_fee_exclusive_cent", 0L);
        expected.put("fee_beneficiary_entity_id", "be_ent_platform");
        // S6 新列:G 恒 0(逐分不变的全部含义——老列一分不动,新列只记 0 与收款方快照)。
        expected.put("gift_cost_cent", 0L);
        expected.put("gift_beneficiary_entity_id", "be_ent_platform"); // V372 归属种子:归娱乐平台公司
        expected.put("distribution_method", "by_rank_tier");
        expected.put("status", "confirmed");
        expected.put("confirmed_at", null);
        expected.put("settled_at", null);
        expected.put("attributed_entity_id", "be_ent_platform"); // V375 all_pass_ticket 全局种子
        expected.put("combo_discount_cent", 0L);
        expected.put("rounding_residual_cent", 0L);
        expected.put("rounding_residual_entity_id", null); // V383 尾差为 0 → 没有责任人
        expected.put("pool_undistributed_cent", 120000L);
        expected.put("pool_undistributed_entity_id", "be_ent_platform");
        expected.put("unverified_deduction_cent", 0L);      // V556 三栏分列与暂挂、超池列
        expected.put("unverified_deduction_entity_id", null);
        expected.put("pool_suspended_cent", 0L);
        expected.put("pool_overflow_cent", 0L);

        Map<String, Object> actual = new HashMap<>(bill(pid));
        actual.remove("created_at");
        actual.remove("updated_at");
        assertThat(actual)
                .as("K9:种子 by_ticket_amount+0 时结算单每一列与改造前(S4 K9)逐分一致,G 恒 0")
                .isEqualTo(expected);

        // 业态份额行:酒吧行 G=0,净份额 = 150000 − 30000 = 120000(与改造前一致)。
        Map<String, Object> barShare = formatShare(billId, "bar");
        assertThat(((Number) barShare.get("gift_cost_cent")).longValue()).isZero();
        assertThat(((Number) barShare.get("net_revenue_cent")).longValue()).isEqualTo(120000L);
    }

    // ───────────────── ② 核销不计提(第十八批 DO 段 522-R1) ─────────────────

    /**
     * 规则按票计 5900:同一张票核销 3 次、另一张票核销 1 次,结算事实 G 一律 0、不带规则 id(改前首笔进池核销计提 5900)。
     * 无池快照的票(纯游乐、餐饮等不含酒吧入场)按 ENUM:52 本不预扣;有池快照的票预扣已在出票时冻结、月结按份计提。
     */
    @Test
    void byTicketAmount_verificationsNoLongerAccrueGiftCost() {
        String pid = newProject();
        String merchant = merchant();
        seedGiftConfig(pid, "by_ticket_amount", 5900L);
        String t1 = "tkt_bta1_" + Long.toHexString(System.nanoTime());
        String t2 = "tkt_bta2_" + Long.toHexString(System.nanoTime());

        verifyPooled(pid, merchant, t1, "vbta1_" + t1, 1);
        verifyPooled(pid, merchant, t1, "vbta2_" + t1, 2);
        verifyPooled(pid, merchant, t1, "vbta3_" + t1, 3);
        verifyPooled(pid, merchant, t2, "vbta1_" + t2, 1);

        for (String no : List.of("ST-VS-vbta1_" + t1, "ST-VS-vbta2_" + t1, "ST-VS-vbta3_" + t1, "ST-VS-vbta1_" + t2)) {
            assertThat(giftOf(no)).as("核销不再计提赠送权益预估成本:" + no).isZero();
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT gift_cost_config_id FROM settlement_transactions WHERE transaction_no = ?",
                String.class, "ST-VS-vbta1_" + t1))
                .as("不计提即不带规则 id").isNull();
    }

    // ───────────────── ⑥ 瀑布:P = R − C − G − F_pool,G 落业态份额行 ─────────────────

    /**
     * 直接落账本形态(消费者产物):收入 100000、费 20000、G 5900 → 池 = 100000 − 0 − 5900 − 20000 = 74100;
     * 无池快照 → 整笔单列未分配;结算单 G 列 5900、归属快照娱乐平台公司;酒吧业态份额行 G=5900、净份额=74100。
     */
    @Test
    void waterfall_availablePoolEqualsRevenueMinusChannelMinusGiftMinusFee() {
        String pid = newProject();
        setRankTier(pid, 1, 9, 10000);
        seedVerified(pid, "bar_wf", 10, 4, 100000L, 20000L, 5900L);

        String billId = settlementService.settleMonth(pid, MONTH);

        Map<String, Object> b = bill(pid);
        assertThat(num(b, "ticket_revenue_cent")).isEqualTo(100000L);
        assertThat(num(b, "gift_cost_cent")).as("G 进结算单留痕").isEqualTo(5900L);
        assertThat(num(b, "comp_service_fee_pooled_cent")).isEqualTo(20000L);
        assertThat(num(b, "pool_undistributed_cent")).as("无池快照:P = R − C − G − F_pool 整笔单列未分配池余额").isEqualTo(74100L);
        assertThat(b.get("gift_beneficiary_entity_id")).as("G 归娱乐平台公司(V372 种子)")
                .isEqualTo("be_ent_platform");

        Map<String, Object> barShare = formatShare(billId, "bar");
        assertThat(((Number) barShare.get("gift_cost_cent")).longValue())
                .as("G 按业态跟核销走:落在酒吧业态行").isEqualTo(5900L);
        assertThat(((Number) barShare.get("net_revenue_cent")).longValue()).isEqualTo(74100L);
    }

    // ───────────────── ⑦ 线性取反净零 / 专属不计提 / 无锚点拒绝 ─────────────────

    /** 同月「核销 + 对应冲正」→ 结算单各金额列(含 G)全部净零。 */
    @Test
    void verificationPlusReversalNetsEveryAmountColumnToZero() {
        String pid = newProject();
        setRankTier(pid, 1, 9, 10000);
        seedVerified(pid, "bar_net6", 5, 2, 50000L, 10000L, 5900L);
        seedReversal(pid, "bar_net6", 5, 2, 50000L, 10000L, 5900L);

        settlementService.settleMonth(pid, MONTH);

        Map<String, Object> b = bill(pid);
        for (String col : List.of("ticket_revenue_cent", "channel_fee_cent", "gift_cost_cent",
                "comp_service_fee_pooled_cent", "available_pool_cent", "distributed_cent",
                "comp_service_fee_exclusive_cent", "combo_discount_cent", "rounding_residual_cent")) {
            assertThat(num(b, col)).as("线性取反后 %s 必须净零", col).isZero();
        }
    }

    /** 专属直付核销不进池,其净额上不扣 G → 不计提(G 是池链扣项,必须落在进池行上月结才看得见)。 */
    @Test
    void exclusiveVerificationDoesNotProvisionGiftCost() {
        String pid = newProject();
        String merchant = merchant();
        seedGiftConfig(pid, "by_ticket_amount", 5900L);
        String ticket = "tkt_ex_" + Long.toHexString(System.nanoTime());
        String vid = "vex_" + ticket;

        settledConsumer.onSettlementSettled(new SettlementSettledEvent(
                vid, AT, "ent_" + ticket, "ord_x", "tt_x", "entry", merchant,
                5, 1, 1, 50000L, AT.plusSeconds(86400), merchant, null, null, pid, ticket));

        assertThat(giftOf("ST-VS-" + vid)).as("专属行不计提 G").isZero();
    }

    /** parent_ticket_id 为空 = 不合规发放数据 → 不计提;核销流水本身照落。 */
    @Test
    void missingParentTicket_refusesGiftAccrual() {
        String pid = newProject();
        String merchant = merchant();
        seedGiftConfig(pid, "by_ticket_amount", 5900L);
        String vid = "vnog_" + Long.toHexString(System.nanoTime());

        settledConsumer.onSettlementSettled(new SettlementSettledEvent(
                vid, AT, "ent_" + vid, "ord_x", "tt_x", "entry", merchant,
                1, 1, 1, 10000L, AT.plusSeconds(86400), null, null, null, pid, null));

        assertThat(giftOf("ST-VS-" + vid)).as("无锚点不计提").isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT verified_amount_cent FROM settlement_transactions WHERE transaction_no = ?",
                Long.class, "ST-VS-" + vid)).isEqualTo(10000L);
    }

    // ─────────────────────────── helpers ───────────────────────────

    private String newProject() {
        String pid = "proj_s6_" + System.nanoTime();
        projectIds.add(pid);
        return pid;
    }

    private String merchant() {
        String m = "bars6_" + Long.toHexString(System.nanoTime());
        merchants.add(m);
        return m;
    }

    /** 项目级 G 预扣规则(该项目所有票种通用),直接生效(is_draft=FALSE)。 */
    private void seedGiftConfig(String projectId, String mode, Long ticketGiftAmountCent) {
        String id = "pgc_s6_" + Long.toHexString(System.nanoTime());
        giftConfigIds.add(id);
        jdbcTemplate.update(
                "INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode,"
                        + " ticket_gift_amount_cent, status, is_draft, updated_by)"
                        + " VALUES (?, ?, NULL, ?, ?, 'active', FALSE, 'tester')",
                id, projectId, mode, ticketGiftAmountCent);
    }

    /** 进池(非专属)核销:同一张票(parent=ticket)的第 used 次核销(allocated 50000/5 次,增量各 10000)。 */
    private void verifyPooled(String projectId, String merchant, String ticket, String verificationId, int used) {
        settledConsumer.onSettlementSettled(new SettlementSettledEvent(
                verificationId, AT.plusSeconds(used), "ent_" + ticket, "ord_x", "tt_x", "entry", merchant,
                5, used, 1, 50000L, AT.plusSeconds(86400), null, null, null, projectId, ticket));
    }

    /** 直接落账本形态的进池核销行(消费者产物,带 G)。 */
    private void seedVerified(String projectId, String merchantId, int verifiedCount, int numPeople,
                              long verifiedCent, long compServiceFeeCent, long giftCostCent) {
        insert(projectId, merchantId, "verification_settled",
                verifiedCount, numPeople, verifiedCent, compServiceFeeCent, giftCostCent);
    }

    private void seedReversal(String projectId, String merchantId, int verifiedCount, int numPeople,
                              long verifiedCent, long compServiceFeeCent, long giftCostCent) {
        insert(projectId, merchantId, "verification_reversed",
                -verifiedCount, -numPeople, -verifiedCent, -compServiceFeeCent, -giftCostCent);
    }

    private void insert(String projectId, String merchantId, String type, int verifiedCount,
                        int numPeople, long verifiedCent, long compServiceFeeCent, long giftCostCent) {
        java.sql.Timestamp ts = java.sql.Timestamp.from(AT);
        String id = "st_s6_" + System.nanoTime();
        com.complex.platform.support.AppendOnlyTestBypass.update(jdbcTemplate, """
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id,
                    entitlement_type, verified_count, total_times, num_people, allocated_revenue_cent,
                    verified_amount_cent, unverified_amount_cent, beneficiary_type, merchant_id, project_id,
                    verification_id, settlement_status, entitlement_valid_to, business_at, created_at, updated_at,
                    comp_service_fee_cent, gift_cost_cent, gift_cost_config_id)
                VALUES (?, ?, ?, ?, 'entry', ?, ?, ?, ?, ?, 0, 'merchant', ?, ?, ?, 'draft', ?, ?, ?, ?, ?, ?, ?)
                """,
                id, "TN-" + id, type, "ent_" + id, verifiedCount,
                Math.max(Math.abs(verifiedCount), 1), numPeople, verifiedCent, verifiedCent,
                merchantId, projectId, "vf_" + id, ts, ts, ts, ts, compServiceFeeCent, giftCostCent,
                // S7 K12 接线守卫要求:G 非零的计提/冲正行必带规则 id(生产路径由消费者同写;夹具挂全局种子)。
                giftCostCent == 0L ? null : "pgc_default");
    }

    private void setRankTier(String projectId, int rankFrom, int rankTo, int shareBps) {
        jdbcTemplate.update(
                "INSERT INTO ticket_distribution_rank_tiers (id, project_id, rank_from, rank_to, share_bps,"
                        + " status, is_draft) VALUES (?, ?, ?, ?, ?, 'active', FALSE)",
                "trt_s6_" + Long.toHexString(System.nanoTime()), projectId, rankFrom, rankTo, shareBps);
    }

    private long giftOf(String transactionNo) {
        return jdbcTemplate.queryForObject(
                "SELECT gift_cost_cent FROM settlement_transactions WHERE transaction_no = ?",
                Long.class, transactionNo);
    }

    private Map<String, Object> bill(String projectId) {
        return jdbcTemplate.queryForMap("SELECT * FROM settlement_bills WHERE project_id = ?", projectId);
    }

    private Map<String, Object> formatShare(String billId, String format) {
        return jdbcTemplate.queryForMap(
                "SELECT * FROM settlement_bill_format_shares WHERE bill_id = ? AND business_format = ?",
                billId, format);
    }

    private static long num(Map<String, Object> row, String col) {
        return ((Number) row.get(col)).longValue();
    }
}
