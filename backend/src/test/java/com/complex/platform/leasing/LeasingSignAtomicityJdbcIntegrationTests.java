package com.complex.platform.leasing;
// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.contract.ContractRecord;
import com.complex.platform.leasing.dto.LeasingSignRequest;
import com.complex.platform.support.TestSecurityActors;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * AUD-002/003 招商签约事务边界 + 四主体权威绑定集成测试。
 * 本类【非事务】(不加 @Transactional)：让被测 LeasingService.signIntent 自身的 @Transactional 真提交/真回滚，
 * 用真库观察原子性；每用例以唯一 subject 标记隔离，末尾按标记清理（audit_events 只增不删，不清）。
 * 注：需独立 rebuild 分支测试库（complex_test，Flyway 与共享库旧 V161-170 冲突需分支库）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
class LeasingSignAtomicityJdbcIntegrationTests {

    @Autowired private LeasingService leasingService;
    @Autowired private JdbcLeasingRepository leasingRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String suffix;
    private String projectId;
    private String subject;   // contract_subject_id 标记（同时是 merchant/binding 三主体快照）
    private String leadId;
    private String intentId;

    @AfterEach
    void tearDown() {
        TestSecurityActors.clear();
        if (suffix == null) {
            return;
        }
        // 先删子表(contract_spaces FK→contracts)，再删主表；全按唯一标记，零跨用例污染。
        jdbcTemplate.update("DELETE FROM contract_spaces WHERE contract_id IN "
                + "(SELECT id FROM contracts WHERE contract_subject_id = ?)", subject);
        jdbcTemplate.update("DELETE FROM contracts WHERE contract_subject_id = ?", subject);
        jdbcTemplate.update("DELETE FROM business_entity_bindings WHERE contract_entity_id = ?", subject);
        jdbcTemplate.update("DELETE FROM merchants WHERE project_id = ?", projectId);
        jdbcTemplate.update("DELETE FROM business_entity_projects WHERE project_id = ?", projectId);
        jdbcTemplate.update("DELETE FROM business_entities WHERE id = ?", subject); // M009-006 夹具主体
        jdbcTemplate.update("DELETE FROM leasing_intents WHERE id = ?", intentId);
        jdbcTemplate.update("DELETE FROM leasing_leads WHERE id = ?", leadId);
        jdbcTemplate.update("DELETE FROM idempotency_records WHERE idempotency_key LIKE ?", "%" + suffix + "%");
        jdbcTemplate.update("DELETE FROM spaces WHERE id LIKE ?", "sp_%" + suffix);
        jdbcTemplate.update("DELETE FROM projects WHERE id = ?", projectId);
    }

    /** AUD-002：签约中途失败（草稿空间不存在）→ 商户/四主体绑定/合同全回滚，无孤儿；线索未置 signed。 */
    @Test
    void signIntentFailureRollsBackMerchantBindingAndContract() {
        seed("sp_ghost_" + newSuffix());   // 幽灵空间：未入 spaces 表 → createDraft 起草校验必抛 CONTRACT_SPACE_NOT_FOUND

        assertThatThrownBy(() -> leasingService.signIntent(intentId, new LeasingSignRequest(
                null, subject, null, null,
                LocalDate.parse("2026-08-01"), LocalDate.parse("2027-07-31"), "sign_" + suffix)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("CONTRACT_SPACE_NOT_FOUND"));

        assertThat(countMerchants()).isZero();         // 商户已建又整体回滚
        assertThat(countActiveBindings()).isZero();    // 四主体绑定已建又整体回滚
        assertThat(countContracts()).isZero();         // 无孤儿合同
        assertThat(leadStatus()).isNotEqualTo("signed");
    }

    /** AUD-003：签约成功建立 active 四主体权威绑定，且可查；重复签约幂等——不重复建商户/绑定/合同。线索不在此置已签约（CG-01）。 */
    @Test
    void signIntentCreatesFourPartyBindingAndReplaysIdempotently() {
        String spaceId = "sp_free_" + newSuffix();
        seedSpace(spaceId);
        seed(spaceId);

        LeasingSignRequest request = new LeasingSignRequest(
                null, subject, null, null,
                LocalDate.parse("2026-08-01"), LocalDate.parse("2027-07-31"), "sign_" + suffix);
        ContractRecord first = leasingService.signIntent(intentId, request);

        assertThat(first.lifecycleStatus()).isEqualTo("drafting");
        assertThat(countMerchants()).isEqualTo(1);
        assertThat(countActiveBindings()).isEqualTo(1);
        assertThat(bindingSubjects()).containsExactly(subject, subject, subject);   // operation/contract/settlement
        assertThat(countContracts()).isEqualTo(1);
        // CG-01（PGM「合同审批全部通过、生效后转为已签约」）：签约只起草合同，线索保持签约前状态（洽谈中）。
        assertThat(leadStatus()).isEqualTo("negotiating");
        // 合同绑到来源意向（V442），供生效后反查线索。
        assertThat(jdbcTemplate.queryForObject("SELECT contract_id FROM leasing_intents WHERE id = ?",
                String.class, intentId)).isEqualTo(first.id());

        // 幂等重放：同意向再次签约 → 同一合同，绑定/商户/合同均不翻倍。
        ContractRecord second = leasingService.signIntent(intentId, request);
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(countMerchants()).isEqualTo(1);
        assertThat(countActiveBindings()).isEqualTo(1);
        assertThat(countContracts()).isEqualTo(1);
    }


    @Test
    void futureSignKeepsCurrentSubjectsEmptyAndRetainsIntentProject() {
        String spaceId = "sp_future_" + newSuffix();
        seedSpace(spaceId);
        seed(spaceId);
        LocalDate future = LocalDate.now(java.time.ZoneOffset.UTC).plusYears(1);
        ContractRecord contract = leasingService.signIntent(intentId, new LeasingSignRequest(
                null, subject, null, null, future, future.plusYears(1), "sign_" + suffix));
        Map<String, Object> merchant = jdbcTemplate.queryForMap(
                "SELECT project_id, business_entity_id, contract_entity_id, settlement_entity_id FROM merchants WHERE id = ?",
                contract.merchantId());
        assertThat(merchant).containsEntry("project_id", projectId)
                .containsEntry("business_entity_id", null).containsEntry("contract_entity_id", null)
                .containsEntry("settlement_entity_id", null);
        assertThat(jdbcTemplate.queryForMap(
                "SELECT status, effective_from, effective_to FROM business_entity_bindings WHERE merchant_id = ?",
                contract.merchantId())).containsEntry("status", "inactive")
                .containsEntry("effective_from", java.sql.Date.valueOf(future)).containsEntry("effective_to", null);
        assertThat(countActiveBindings()).isZero();
        assertThat(countMerchants()).isEqualTo(1);
    }

    /**
     * FS-024 复核（ENUM L195 的后果只是「未指定的不得开通任何结算与分账」）：线索阶段未定业态的签约自动建档落「其他」，
     * 此时档案里没有主管公司可填，签约不得因主管公司必填而 400；商户以 other 建档、主管公司与理由为空，后果由结算/分账写口守住。
     */
    @Test
    void signIntentWithUndecidedBusinessTypeCreatesOtherMerchantWithoutSupervisingCompany() {
        String spaceId = "sp_other_" + newSuffix();
        seedSpace(spaceId);
        seed(spaceId, null);
        ContractRecord contract = leasingService.signIntent(intentId, new LeasingSignRequest(
                null, subject, null, null, LocalDate.parse("2026-08-01"), LocalDate.parse("2027-07-31"), "sign_" + suffix));
        assertThat(jdbcTemplate.queryForMap(
                "SELECT merchant_type, supervising_company_id, supervising_company_reason FROM merchants WHERE id = ?",
                contract.merchantId()))
                .containsEntry("merchant_type", "other").containsEntry("supervising_company_id", null)
                .containsEntry("supervising_company_reason", null);
        assertThat(countActiveBindings()).isEqualTo(1);
        assertThat(countContracts()).isEqualTo(1);
    }

    /**
     * 第十八批 DQ 段第 716 条 716-R3a（规矩 63：非自营〔含合作方式未定〕商户的运营主体不能是平台自己的公司；城市项目公司按角色认）：不选签约商户、合同主体是
     * 城市项目公司（运营主体缺省＝合同主体），签约自动建的商户合作方式为空——新建绑定被拒 MERCHANT_OPERATION_ENTITY_NOT_ALLOWED，商户、绑定、合同全回滚，
     * 线索未置已签约。改前签约成功：断言红。
     */
    @Test
    void signIntentWithPlatformOwnCompanyAsOperationRollsBack() {
        String spaceId = "sp_own_" + newSuffix();
        seedSpace(spaceId);
        seed(spaceId);
        jdbcTemplate.update("UPDATE business_entities SET entity_role = 'project_company' WHERE id = ?", subject);

        assertThatThrownBy(() -> leasingService.signIntent(intentId, new LeasingSignRequest(
                null, subject, null, null,
                LocalDate.parse("2026-08-01"), LocalDate.parse("2027-07-31"), "sign_" + suffix)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("MERCHANT_OPERATION_ENTITY_NOT_ALLOWED"));
        assertThat(countMerchants()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM business_entity_bindings WHERE contract_entity_id = ?",
                Integer.class, subject)).isZero();
        assertThat(countContracts()).isZero();
        assertThat(leadStatus()).isNotEqualTo("signed");
    }

    // ---- helpers ----

    private String newSuffix() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        projectId = "lease_project_" + suffix;
        jdbcTemplate.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES (?, 'complex', '签约项目', 'active', now(), now())", projectId);
        subject = "be_test_" + suffix;
        leadId = "lead_aud_" + suffix;
        intentId = "intent_aud_" + suffix;
        return suffix;
    }

    private void seed(String intendedSpaceId) {
        seed(intendedSpaceId, "retail");
    }

    private void seed(String intendedSpaceId, String intendedBusinessType) {
        var actor = new com.complex.platform.access.AccessActor("usr_admin", "platform_admin_user", "platform_admin", projectId, null, "active");
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(actor, "token", java.util.List.of()));
        Instant now = Instant.now();
        // M009-006：四类主体绑定要求主体真实存在（BEQR-143/PGM-026），合同主体须先在 business_entities 建档。
        jdbcTemplate.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) "
                + "VALUES (?, ?, 'management_company', 'active', now(), now())", subject, "签约测试合同主体");
        jdbcTemplate.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES (?, ?)", subject, projectId);
        leasingRepository.saveLead(new LeasingLeadRecord(leadId, "签约测试联系人", "13800002222", "referral",
                intendedBusinessType, intendedSpaceId, null, null, "usr_sales", "negotiating", null, null, projectId, now, now));
        leasingRepository.saveIntent(new LeasingIntentRecord(intentId, leadId, "pending_signing", intendedSpaceId,
                null, Map.of(), now, "usr_supervisor", projectId, now, now));
    }

    private void seedSpace(String spaceId) {
        jdbcTemplate.update("INSERT INTO spaces (id, project_id, merchant_id, parent_space_id, space_name, "
                + "space_type, floor_no, area_square_meter, status, created_at, updated_at) "
                + "VALUES (?, ?, NULL, NULL, ?, 'shop', '1F', 88.0, 'active', now(), now())",
                spaceId, projectId, "签约测试铺位");
    }

    private int countMerchants() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM merchants WHERE project_id = ?", Integer.class, projectId);
    }

    private int countActiveBindings() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM business_entity_bindings WHERE contract_entity_id = ? AND status = 'active'",
                Integer.class, subject);
    }

    private java.util.List<String> bindingSubjects() {
        String joined = jdbcTemplate.queryForObject(
                "SELECT operation_entity_id || ',' || contract_entity_id || ',' || settlement_entity_id "
                        + "FROM business_entity_bindings WHERE contract_entity_id = ? AND status = 'active'",
                String.class, subject);
        return java.util.List.of(joined.split(","));
    }

    private int countContracts() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM contracts WHERE contract_subject_id = ?", Integer.class, subject);
    }

    private String leadStatus() {
        return leasingRepository.findLeadById(leadId).orElseThrow().status();
    }
}
