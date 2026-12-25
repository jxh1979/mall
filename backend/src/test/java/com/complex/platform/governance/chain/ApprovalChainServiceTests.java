package com.complex.platform.governance.chain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.StaffLevelAssignment;
import com.complex.platform.access.StaffLevelRecord;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.review.ApprovalLevel;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

// M087（PGM-1.7.1「发起单据时只需指定该事项的最终审批人，系统按组织层级自动补全从发起人到该最终审批人之间的全部直接上级节点」
// 「需要平行线审批的另行指定该条线的最终审批人……每个部门或业务线须预先设定其平行审批的最低起点层级」）：链生成规则。
// 文件版本：V0.04
class ApprovalChainServiceTests {

    @Test
    void hrBoundaryIsThreeOrganizationLevelsBeforeRecusingTheInitiator() {
        repository.superiors.putAll(Map.of("employee", "s1", "s1", "s2", "s2", "s3", "s3", "s4"));
        assertThat(chain.generate("hr1", "s1", "employee", ApprovalLevel.HR_THREE_LEVELS_UP, null, List.of()))
                .extracting(ApprovalChainNode::approverId).containsExactly("s2", "s3");
        assertThat(chain.generate("hr2", "employee", "employee", ApprovalLevel.HR_THREE_LEVELS_UP, null, List.of()))
                .extracting(ApprovalChainNode::approverId).containsExactly("s1", "s2", "s3");
    }

    @Test
    void incompleteHrHierarchyRemainsPendingWithoutBorrowingHigherLevels() {
        repository.superiors.putAll(Map.of("employee", "s1", "s1", "s2"));
        assertThat(chain.generate("hr3", "s1", "employee", ApprovalLevel.HR_THREE_LEVELS_UP, null, List.of())).isEmpty();
    }

    // 第 830 条（规矩 74「再加域公司审批」）：链顶不设上级时按实有几级；老板本人发起、主线没人的放一个角色节点。
    @Test
    void hrLineEndsAtSomeoneWithoutASuperiorAndFallsBackToTheDomainCompany() {
        repository.superiors.putAll(Map.of("leader", "manager", "manager", "owner"));
        assertThat(hr("manager", "leader")).extracting(ApprovalChainNode::approverId).containsExactly("owner");
        assertThat(hr("hr_office", "manager")).extracting(ApprovalChainNode::approverId).containsExactly("owner");
        assertThat(hr("owner", "manager")).singleElement().satisfies(node -> {
            assertThat(node.approverKind()).isEqualTo(ApprovalChainNode.KIND_ROLE);
            assertThat(node.approverId()).isNull();
            assertThat(node.lineCode()).isEqualTo(ApprovalChainNode.MAIN_LINE);
        });
    }

    private List<ApprovalChainNode> hr(String initiator, String employee) {
        return chain.generate("hr4", initiator, employee, ApprovalLevel.HR_THREE_LEVELS_UP, null, List.of(), 3, "owner"::equals);
    }

    private final HierarchyRepository repository = new HierarchyRepository();
    private final ApprovalChainService chain = new ApprovalChainService(repository,
            new AuthorizationService(rankRepository(Map.of("usr_fin_entry", 3, "usr_fin_mid", 6, "usr_fin_lead", 12))));

    @Test
    void mainLineFollowsDirectSuperiorsUpToTheDesignatedFinalApprover() {
        repository.superiors.putAll(Map.of("usr_a", "usr_b", "usr_b", "usr_c", "usr_c", "usr_d"));
        var nodes = chain.generate("r1", "usr_a", null, ApprovalLevel.TWO_LEVELS_UP, "usr_d", List.of());
        assertThat(nodes).extracting(ApprovalChainNode::approverId).containsExactly("usr_b", "usr_c", "usr_d");
        assertThat(nodes).extracting(ApprovalChainNode::seq).containsExactly(1, 2, 3);
        assertThat(nodes).allMatch(node -> ApprovalChainNode.MAIN_LINE.equals(node.lineCode()) && node.pending());
    }

    @Test
    void policyTierIsOnlyTheLowerBoundForNodeCountWhenNoFinalApproverIsDesignated() {
        repository.superiors.putAll(Map.of("usr_a", "usr_b", "usr_b", "usr_c", "usr_c", "usr_d"));
        assertThat(chain.generate("r2", "usr_a", null, ApprovalLevel.ONE_LEVEL_UP, null, List.of()))
                .extracting(ApprovalChainNode::approverId).containsExactly("usr_b");
        assertThat(chain.generate("r3", "usr_a", null, ApprovalLevel.TWO_LEVELS_UP, null, List.of()))
                .extracting(ApprovalChainNode::approverId).containsExactly("usr_b", "usr_c");
        var top = chain.generate("r4", "usr_a", null, ApprovalLevel.TOP_AUTHORITY, null, List.of());
        assertThat(top).extracting(ApprovalChainNode::approverKind).containsExactly("user", "user", "user", "master");
        assertThatThrownBy(() -> chain.generate("r4b", "usr_a", null, ApprovalLevel.TOP_AUTHORITY, "usr_b", List.of()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FINAL_APPROVER_BELOW_POLICY_MINIMUM")); // I7-03：最高权限事项不得用指定最终审批人缩短主线
        assertThat(chain.generate("r4c", "usr_a", null, ApprovalLevel.TOP_AUTHORITY, "usr_d", List.of()))
                .extracting(ApprovalChainNode::approverKind).containsExactly("user", "user", "user", "master");
    }

    @Test
    void designatedFinalApproverMustBeOnTheChainAndNotBelowThePolicyMinimum() {
        repository.superiors.putAll(Map.of("usr_a", "usr_b", "usr_b", "usr_c"));
        assertThatThrownBy(() -> chain.generate("r5", "usr_a", null, ApprovalLevel.ONE_LEVEL_UP, "usr_stranger", List.of()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FINAL_APPROVER_NOT_IN_CHAIN"));
        assertThatThrownBy(() -> chain.generate("r6", "usr_a", null, ApprovalLevel.TWO_LEVELS_UP, "usr_b", List.of()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FINAL_APPROVER_BELOW_POLICY_MINIMUM"));
    }

    @Test
    void initiatorAndBeneficiaryNeverBecomeNodesAndMissingHierarchyLeavesTheChainEmpty() {
        repository.superiors.putAll(Map.of("usr_a", "usr_benef", "usr_benef", "usr_c"));
        assertThat(chain.generate("r7", "usr_a", "usr_benef", ApprovalLevel.TWO_LEVELS_UP, null, List.of()))
                .extracting(ApprovalChainNode::approverId).containsExactly("usr_c");
        assertThat(chain.generate("r8", "usr_orphan", null, ApprovalLevel.ONE_LEVEL_UP, null, List.of())).isEmpty();
        assertThat(chain.generate("r9", "usr_x", null, ApprovalLevel.SPECIFIC_ROLE, null, List.of())).isEmpty(); // R-003：角色审批事项无组织层级同样不生成
        repository.superiors.putAll(Map.of("usr_x", "usr_y", "usr_y", "usr_z"));
        assertThat(chain.generate("r9b", "usr_x", null, ApprovalLevel.SPECIFIC_ROLE, null, List.of()))
                .extracting(ApprovalChainNode::approverKind, ApprovalChainNode::approverId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("user", "usr_y"), org.assertj.core.groups.Tuple.tuple("role", null)); // 直接上级 → 链尾角色节点
        assertThat(chain.generate("r9c", "usr_x", null, ApprovalLevel.SPECIFIC_ROLE, "usr_z", List.of()))
                .extracting(ApprovalChainNode::approverId).containsExactly("usr_y", "usr_z"); // 指定最终审批人：补全到该人，无独立角色节点
        assertThat(chain.generate("r9d", "usr_x", null, ApprovalLevel.SPECIFIC_ROLE, null, List.of(), 2))
                .extracting(ApprovalChainNode::approverId).containsExactly("usr_y", "usr_z", null); // I7-01：策略 requiredLevel 作直接上级节点数下限（与档位链一致）
        assertThatThrownBy(() -> chain.generate("r9e", "usr_x", null, ApprovalLevel.SPECIFIC_ROLE, "usr_y", List.of(), 2))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FINAL_APPROVER_BELOW_POLICY_MINIMUM"));
    }

    @Test
    void aLegacyParallelLineNamedMainCannotSupplyTheMissingSupervisorChain() {
        repository.lines.put("main", new SupervisorReviewRepository.ApprovalLine("main", "旧线", 1, "usr_fin_entry", "active"));
        assertThatThrownBy(() -> chain.generate("legacy", "usr_orphan", null, ApprovalLevel.ONE_LEVEL_UP, null,
                List.of(new ApprovalChainService.ParallelLine(" main ", "usr_fin_entry"))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("APPROVAL_LINE_CODE_RESERVED"));
    }

    @Test
    void parallelLineFillsFromItsEntryPersonUpToItsFinalApproverSkippingBelowMinimumStartRank() {
        repository.superiors.putAll(Map.of("usr_a", "usr_b", "usr_fin_entry", "usr_fin_mid", "usr_fin_mid", "usr_fin_lead"));
        repository.lines.put("finance", new SupervisorReviewRepository.ApprovalLine("finance", "财务线", 6, "usr_fin_entry", "active"));
        var nodes = chain.generate("r10", "usr_a", null, ApprovalLevel.ONE_LEVEL_UP, null,
                List.of(new ApprovalChainService.ParallelLine("finance", "usr_fin_lead")));
        assertThat(nodes).extracting(ApprovalChainNode::lineCode).containsExactly("main", "finance", "finance");
        assertThat(nodes.stream().filter(n -> "finance".equals(n.lineCode())).map(ApprovalChainNode::approverId))
                .containsExactly("usr_fin_mid", "usr_fin_lead"); // usr_fin_entry rank 3 < 最低起点 6，不生成
        assertThatThrownBy(() -> chain.generate("r11", "usr_a", null, ApprovalLevel.ONE_LEVEL_UP, null,
                List.of(new ApprovalChainService.ParallelLine("legal", "usr_fin_lead"))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("APPROVAL_LINE_NOT_CONFIGURED"));
    }

    // 第 1184 条（PGM:528「另行指定该条线的最终审批人」；裁决 79 商户卡不经平台）：商户财务复核线不读平台的审批线配置，直接是发起人指定的那一位。
    @Test
    void merchantFinanceLineNeedsNoPlatformSettingAndGoesStraightToTheNamedPerson() {
        repository.superiors.putAll(Map.of("usr_a", "usr_b"));
        repository.lines.put("merchant_finance_review",
                new SupervisorReviewRepository.ApprovalLine("merchant_finance_review", "平台误配", 1, "usr_platform", "active"));
        assertThat(merchantFinance("usr_shop_fin")).extracting(ApprovalChainNode::lineCode, ApprovalChainNode::approverId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("main", "usr_b"),
                        org.assertj.core.groups.Tuple.tuple("merchant_finance_review", "usr_shop_fin"));
        repository.lines.clear();
        assertThat(merchantFinance("usr_shop_fin")).hasSize(2);
        assertThatThrownBy(() -> merchantFinance(" ")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> merchantFinance("usr_a"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("APPROVAL_LINE_EMPTY"));
    }

    private List<ApprovalChainNode> merchantFinance(String finalApproverId) {
        return chain.generate("r13", "usr_a", null, ApprovalLevel.ONE_LEVEL_UP, null,
                List.of(new ApprovalChainService.ParallelLine("merchant_finance_review", finalApproverId)));
    }

    @Test
    void cyclesInTheHierarchyStopAtTheFirstRepeat() {
        repository.superiors.putAll(Map.of("usr_a", "usr_b", "usr_b", "usr_a"));
        assertThat(chain.generate("r12", "usr_a", null, ApprovalLevel.TOP_AUTHORITY, null, List.of()))
                .extracting(ApprovalChainNode::approverKind).containsExactly("user", "master");
    }

    private static AccessRepository rankRepository(Map<String, Integer> ranks) {
        AccessRepository repo = Mockito.mock(AccessRepository.class);
        Mockito.when(repo.findStaffLevelAssignment(ArgumentMatchers.anyString())).thenAnswer(invocation -> {
            String userId = invocation.getArgument(0);
            Integer rank = ranks.get(userId);
            return rank == null ? Optional.empty() : Optional.of(new StaffLevelAssignment(
                    userId, "lvl_rank_" + rank, null, "CNY", null, null, null, "x", Instant.parse("2026-06-14T00:00:00Z")));
        });
        Mockito.when(repo.findStaffLevelById(ArgumentMatchers.anyString())).thenAnswer(invocation -> {
            String levelId = invocation.getArgument(0);
            int rank = Integer.parseInt(levelId.substring("lvl_rank_".length()));
            return Optional.of(new StaffLevelRecord(levelId, "M", "lower", rank, null, "active", Instant.parse("2026-06-14T00:00:00Z")));
        });
        return repo;
    }

    private static final class HierarchyRepository implements SupervisorReviewRepository {
        final Map<String, String> superiors = new LinkedHashMap<>();
        final Map<String, ApprovalLine> lines = new LinkedHashMap<>();

        @Override
        public SupervisorReviewDecisionRecord saveSupervisorReview(SupervisorReviewDecisionRecord record) {
            return record;
        }

        @Override
        public Optional<SupervisorReviewDecisionRecord> findPendingSupervisorReviewById(String reviewId) {
            return Optional.empty();
        }

        @Override
        public Optional<String> findDirectSuperior(String userId) {
            return Optional.ofNullable(superiors.get(userId));
        }

        @Override
        public Optional<ApprovalLine> findApprovalLine(String lineCode) {
            return Optional.ofNullable(lines.get(lineCode));
        }
    }
}
