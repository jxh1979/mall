package com.complex.platform.settlement;
// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.TestSecurityActors;
import java.time.Instant;
import java.time.YearMonth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 六业态收入归属(terminology-canonical §三)落库 + 接结算 验收(V318/V319)。
 *
 * <ol>
 *   <li>解析优先级:项目特例 > 平台默认 > 未配置(null);</li>
 *   <li>通票 settleMonth 把归属主体标注进 settlement_bills.attributed_entity_id;</li>
 *   <li>（M010-001：原第三条「parent_entity_id 层级落库可读回」随固定父链列删除而移除；BEQR-144/PGM-018 多对多协作。）</li>
 * </ol>
 * 走真实 Flyway 迁移库(complex_test);须主会话串行跑(勿与其它 Flyway 集成测试并发)。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
class RevenueStreamAttributionJdbcIntegrationTests {

    private static final String PROJECT = "proj_rsa_it";
    private static final String ENT_DEFAULT = "be_rsa_ent_default";   // 平台默认娱乐平台公司
    private static final String ENT_PROJECT = "be_rsa_ent_project";   // 项目特例娱乐平台公司
    private static final YearMonth MONTH = YearMonth.of(2013, 5);

    @Autowired
    private RevenueStreamAttributionRepository attributionRepository;

    @Autowired
    private TicketDistributionSettlementService settlementService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        TestSecurityActors.asPlatformAdmin();
        cleanup();
    }

    @AfterEach
    void tearDown() {
        cleanup();
        TestSecurityActors.clear();
    }

    private void cleanup() {
        jdbcTemplate.update("DELETE FROM revenue_stream_attribution WHERE id LIKE 'rsa_it_%'");
        // S8/V375:全局 all_pass_ticket 归属是种子行——本类对「平台默认」的 upsert 会按唯一键原地改写该行
        //   (id 不变),DELETE 按 id 清不掉 → 显式还原指回娱乐平台公司,不让改写泄漏给后续测试类。
        jdbcTemplate.update("UPDATE revenue_stream_attribution"
                + " SET management_entity_id = 'be_ent_platform', beneficiary_kind = 'entity'"
                + " WHERE revenue_stream = 'all_pass_ticket' AND project_id IS NULL"
                + "   AND status = 'active' AND is_draft = FALSE");
        jdbcTemplate.update(
                "DELETE FROM settlement_items WHERE bill_id IN (SELECT id FROM settlement_bills WHERE project_id = ?)",
                PROJECT);
        jdbcTemplate.update("DELETE FROM settlement_bills WHERE project_id = ?", PROJECT);
        jdbcTemplate.update("DELETE FROM business_entities WHERE id IN (?, ?)", ENT_DEFAULT, ENT_PROJECT);
    }

    @Test
    void resolvePrefersProjectOverrideThenDefaultThenNull() {
        // 项目未配置 → 回落 V375 全局种子(通票收入 → 娱乐平台公司),S8 起不再是 null
        assertThat(attributionRepository.resolveManagementEntity(PROJECT, "all_pass_ticket"))
                .isEqualTo("be_ent_platform");

        // 平台默认
        attributionRepository.upsert(new RevenueStreamAttributionRecord(
                "rsa_it_default", null, "all_pass_ticket", ENT_DEFAULT, "active", "tester", Instant.now()));
        assertThat(attributionRepository.resolveManagementEntity(PROJECT, "all_pass_ticket")).isEqualTo(ENT_DEFAULT);
        assertThat(attributionRepository.resolveManagementEntity(null, "all_pass_ticket")).isEqualTo(ENT_DEFAULT);

        // 项目特例覆盖默认
        attributionRepository.upsert(new RevenueStreamAttributionRecord(
                "rsa_it_project", PROJECT, "all_pass_ticket", ENT_PROJECT, "active", "tester", Instant.now()));
        assertThat(attributionRepository.resolveManagementEntity(PROJECT, "all_pass_ticket")).isEqualTo(ENT_PROJECT);
        // 别的项目仍走默认
        assertThat(attributionRepository.resolveManagementEntity("proj_other", "all_pass_ticket"))
                .isEqualTo(ENT_DEFAULT);

        // 未配置的业态流仍 null
        assertThat(attributionRepository.resolveManagementEntity(PROJECT, "venue_rent")).isNull();

        // upsert 覆盖同键(项目特例改指向默认实体)
        attributionRepository.upsert(new RevenueStreamAttributionRecord(
                "rsa_it_project2", PROJECT, "all_pass_ticket", ENT_DEFAULT, "active", "tester", Instant.now()));
        assertThat(attributionRepository.resolveManagementEntity(PROJECT, "all_pass_ticket")).isEqualTo(ENT_DEFAULT);
    }

    /**
     * 1202-R1（PGM:498「不追溯改变历史」）：换过公司的取那一刻在用的；那时只有平台默认的取默认；那时还没有任何归属的取现行；草案不算。
     * NEW4-R1：批了没用过就被顶掉的不算；出厂行同样没有启用时刻，但用过，照算。
     */
    @Test
    void resolvesTheCompanyInForceAtThatMoment() {
        row("rent1", PROJECT, "venue_rent", ENT_DEFAULT, "2025-01-01T00:00:00Z", false);
        jdbcTemplate.update("UPDATE revenue_stream_attribution SET status = 'inactive', updated_at = TIMESTAMPTZ '2025-12-05 12:00:00Z' WHERE id = 'rsa_it_rent1'");
        row("rent2", PROJECT, "venue_rent", ENT_PROJECT, "2025-12-05T12:00:00Z", false);
        assertThat(companyAt(PROJECT, "venue_rent", "2025-11-30T23:59:59Z")).as("换公司前").isEqualTo(ENT_DEFAULT);
        assertThat(companyAt(PROJECT, "venue_rent", "2025-12-05T11:59:00Z")).isEqualTo(ENT_DEFAULT);
        assertThat(companyAt(PROJECT, "venue_rent", "2025-12-05T12:00:00Z")).as("换的那一刻起").isEqualTo(ENT_PROJECT);
        assertThat(companyAt(PROJECT, "venue_rent", "2024-12-31T00:00:00Z")).as("那时还没有任何归属，取现行").isEqualTo(ENT_PROJECT);

        row("goods1", null, "supply_goods", ENT_DEFAULT, "2025-01-01T00:00:00Z", false);
        row("goods2", PROJECT, "supply_goods", ENT_PROJECT, "2025-12-05T12:00:00Z", false);
        assertThat(companyAt(PROJECT, "supply_goods", "2025-11-30T00:00:00Z")).as("那时只有平台默认").isEqualTo(ENT_DEFAULT);
        assertThat(companyAt(PROJECT, "supply_goods", "2025-12-31T00:00:00Z")).as("本综合体的先于平台默认").isEqualTo(ENT_PROJECT);

        row("draft", "proj_rsa_it_draft", "venue_rent", ENT_PROJECT, "2025-01-01T00:00:00Z", true);
        assertThat(companyAt("proj_rsa_it_draft", "venue_rent", "2025-12-31T00:00:00Z")).as("只有草案").isNull();

        replaced("factory", null, ENT_DEFAULT, null);
        replaced("never", "proj_rsa_it_never", ENT_PROJECT, "2025-12-05");
        row("rent3", null, "venue_rent", ENT_PROJECT, "2025-12-05T12:00:00Z", false);
        assertThat(companyAt("proj_rsa_it_never", "venue_rent", "2025-11-30T00:00:00Z")).as("换之前归出厂那家").isEqualTo(ENT_DEFAULT);
    }

    /** 2025-12-05 被替换、没有启用时刻的场地租金归属；生效起始日期空＝出厂行。 */
    private void replaced(String key, String project, String entity, String effectiveFrom) {
        jdbcTemplate.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, is_draft,"
                + " effective_from, updated_by, updated_at) VALUES (?, ?, 'venue_rent', ?, 'entity', 'inactive', FALSE, CAST(? AS DATE), 'tester',"
                + " TIMESTAMPTZ '2025-12-05 12:00:00Z')", "rsa_it_" + key, project, entity, effectiveFrom);
    }

    private void row(String key, String project, String stream, String entity, String since, boolean draft) {
        jdbcTemplate.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, is_draft,"
                + " updated_by, updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', ?, 'tester', ?)", "rsa_it_" + key, project, stream, entity, draft,
                java.sql.Timestamp.from(Instant.parse(since)));
    }

    private String companyAt(String project, String stream, String at) {
        return attributionRepository.resolveManagementEntity(project, stream, Instant.parse(at));
    }

    @Test
    void settleMonthStampsAttributedEntityOnBill() {
        attributionRepository.upsert(new RevenueStreamAttributionRecord(
                "rsa_it_project", PROJECT, "all_pass_ticket", ENT_PROJECT, "active", "tester", Instant.now()));

        // 空项目也会写出一张(零额)结算单;断言归属主体被标注。
        settlementService.settleMonth(PROJECT, MONTH);

        String attributed = jdbcTemplate.queryForObject(
                "SELECT attributed_entity_id FROM settlement_bills WHERE project_id = ?", String.class, PROJECT);
        assertThat(attributed).isEqualTo(ENT_PROJECT);
    }
}
