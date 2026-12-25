package com.complex.platform.governance.chain;

// 文件版本：V0.09

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.review.ApprovalLevel;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import static com.complex.platform.common.Strings.requireText;

/**
 * M087 审批链引擎（PGM-1.7.1「审批链不由发起人选择档位：发起单据时只需指定该事项的最终审批人，系统按组织层级自动补全从发起人到该
 * 最终审批人之间的全部直接上级节点，逐级审批；需要平行线审批的另行指定该条线的最终审批人……向下自动补全，每个部门或业务线须预先设定
 * 其平行审批的最低起点层级」；PGM-1.10.1「审批链按……只指定最终审批人、系统自动补全中间层级……生成，不由发起人选择档位」）。
 *
 * <ul>
 *   <li>主线节点 = 发起人的直接上级链；既有档位（上一级 / 上两级 / 最高权限）只作节点数下限，最高权限在链尾追加主会话节点；</li>
 *   <li>指定最终审批人时其必须在发起人上级链上且不低于档位下限，主线 = 发起人到该人之间的全部直接上级；</li>
 *   <li>平行线自该线预设起点人沿直接上级向上补全至该线最终审批人，低于该线最低起点层级（level_rank）的节点不生成；</li>
 *   <li>specific_role 策略（R-003「退款等角色审批也走组织链」）同样走直接上级链：未指定最终审批人时为策略级别数（下限）的直接上级 + 链尾按角色解析的节点，
 *       指定时补全到该人（该人须经角色持有审批权限，由服务层在发起与末节点裁决时把关）；申请人与直接受益人不得成为节点
 *       （PGM-1.7.1「申请人与直接受益人不得审批与自己相关的申请」）；</li>
 *   <li>组织层级不可解析（发起人无直接上级）时不生成节点：单据保持待审且无人可裁决（fail-closed），层级补齐后可重生成。</li>
 * </ul>
 */
public class ApprovalChainService {

    private static final int MAX_DEPTH = 20;
    /** 第 1184 条：商户卡更正的财务复核在本店，直接到发起人指定的本店财务，不读平台配置的审批线（第十八批裁决 79）。 */
    public static final String MERCHANT_FINANCE_LINE = "merchant_finance_review";
    /** CG-12（BSM:1478「直属领导、向上三级」）：HR 会签档位主线固定取该员工直属上级链前三级。 */
    static final int HR_CHAIN_LEVELS = 3;

    /** 平行线：另行指定该条线的最终审批人。 */
    public record ParallelLine(String lineCode, String finalApproverId) {
    }

    private final SupervisorReviewRepository repository;
    private final AuthorizationService authorizationService;

    public ApprovalChainService(SupervisorReviewRepository repository, AuthorizationService authorizationService) {
        this.repository = repository;
        this.authorizationService = authorizationService;
    }

    public List<ApprovalChainNode> generate(String reviewId, String initiatedBy, String beneficiaryId, ApprovalLevel level,
                                            String finalApproverId, List<ParallelLine> parallelLines) {
        return generate(reviewId, initiatedBy, beneficiaryId, level, finalApproverId, parallelLines, 1);
    }

    /** @param roleChainFloor specific_role 策略主线的直接上级节点数下限（策略 requiredLevel；I7-01，与档位链「档位只作下限」同一规则）。 */
    public List<ApprovalChainNode> generate(String reviewId, String initiatedBy, String beneficiaryId, ApprovalLevel level,
                                            String finalApproverId, List<ParallelLine> parallelLines, int roleChainFloor) {
        return generate(reviewId, initiatedBy, beneficiaryId, level, finalApproverId, parallelLines, roleChainFloor, id -> false);
    }

    /** @param withoutSuperior 该账号是否不设上级（商户老板、最高权限）：人事主线不足三级时，据此分清是到顶了还是上级没维护。 */
    public List<ApprovalChainNode> generate(String reviewId, String initiatedBy, String beneficiaryId, ApprovalLevel level, String finalApproverId,
                                            List<ParallelLine> parallelLines, int roleChainFloor, Predicate<String> withoutSuperior) {
        List<ApprovalChainNode> nodes = new ArrayList<>();
        if (level == ApprovalLevel.SPECIFIC_ROLE) {
            // R-003（PGM-1.7.1「只需指定该事项的最终审批人，系统按组织层级自动补全全部直接上级节点」）：角色审批事项也走组织链。
            // 未指定最终审批人：直接上级 → 链尾角色节点（任一经角色持有审批权限者裁决）；指定：补全到该人，无独立角色节点；
            // 无组织层级：不生成节点（fail-closed，与档位链一致）。
            List<String> path = superiorPath(initiatedBy, initiatedBy, beneficiaryId);
            boolean designated = finalApproverId != null && !finalApproverId.isBlank();
            List<String> main;
            int floor = Math.max(1, roleChainFloor); // I7-01：策略级别作直接上级节点数下限（与档位链一致）
            if (designated) {
                int index = path.indexOf(finalApproverId);
                if (index < 0) {
                    throw ApiException.badRequest("FINAL_APPROVER_NOT_IN_CHAIN", "指定的最终审批人不在发起人的直接上级链上");
                }
                if (index + 1 < Math.min(floor, path.size())) {
                    throw ApiException.badRequest("FINAL_APPROVER_BELOW_POLICY_MINIMUM", "指定的最终审批人低于该事项要求的审批层级下限");
                }
                main = path.subList(0, index + 1);
            } else {
                main = path.subList(0, Math.min(floor, path.size()));
            }
            int seq = 1;
            for (String approver : main) {
                nodes.add(node(reviewId, ApprovalChainNode.MAIN_LINE, seq++, ApprovalChainNode.KIND_USER, approver));
            }
            if (!designated && !main.isEmpty()) {
                nodes.add(node(reviewId, ApprovalChainNode.MAIN_LINE, seq, ApprovalChainNode.KIND_ROLE, null));
            }
        } else if (level == ApprovalLevel.HR_THREE_LEVELS_UP) {
            // CG-12（BSM:1478 / BSM:1487「须经 HR 与该员工直属领导、向上三级复核后生效」；PGM-1.7.1「申请人与直接受益人不得审批与自己相关的申请」）：
            // 先固定直属起三个组织层级，再在该边界内排除申请人与受益人，不能借第四级补人数。
            // 三级配置不完整时整条链保持待处理；HR 会签由服务层按员工部门自动解析。
            // 第 830 条（规矩 74）：链顶是不设上级的人时按实有几级生成。
            String start = beneficiaryId == null || beneficiaryId.isBlank() ? initiatedBy : beneficiaryId;
            List<String> path = superiorPath(start, null, null);
            String top = path.isEmpty() ? start : path.getLast();
            if (path.size() < HR_CHAIN_LEVELS && !withoutSuperior.test(top)) return nodes;
            List<String> main = path.subList(0, Math.min(HR_CHAIN_LEVELS, path.size())).stream()
                    .filter(id -> !Objects.equals(id, initiatedBy) && !Objects.equals(id, beneficiaryId)).toList();
            if (main.isEmpty()) {
                if (!Objects.equals(top, initiatedBy)) return nodes;
                // 规矩 74「再加域公司审批」：老板本人发起、主线没有别人，由该店所属经营域的公司审批（判人见 StaffHrRoutingService.canReviewNode）。
                nodes.add(node(reviewId, ApprovalChainNode.MAIN_LINE, 1, ApprovalChainNode.KIND_ROLE, null));
            }
            if (finalApproverId != null && !finalApproverId.isBlank() && !main.contains(finalApproverId)) {
                throw ApiException.badRequest("FINAL_APPROVER_NOT_IN_CHAIN", "指定的最终审批人不在该员工直属领导向上三级之内");
            }
            int seq = 1;
            for (String approver : main) {
                nodes.add(node(reviewId, ApprovalChainNode.MAIN_LINE, seq++, ApprovalChainNode.KIND_USER, approver));
            }
        } else {
            List<String> path = superiorPath(initiatedBy, initiatedBy, beneficiaryId);
            int floor = level == ApprovalLevel.ONE_LEVEL_UP ? 1 : level == ApprovalLevel.TWO_LEVELS_UP ? 2 : path.size();
            List<String> main;
            if (finalApproverId != null && !finalApproverId.isBlank()) {
                int index = path.indexOf(finalApproverId);
                if (index < 0) {
                    throw ApiException.badRequest("FINAL_APPROVER_NOT_IN_CHAIN", "指定的最终审批人不在发起人的直接上级链上");
                }
                if (index + 1 < Math.min(floor, path.size())) { // I7-03：最高权限事项亦不得用指定最终审批人缩短主线（下限 = 整条直接上级链）
                    throw ApiException.badRequest("FINAL_APPROVER_BELOW_POLICY_MINIMUM", "指定的最终审批人低于该事项要求的审批层级下限");
                }
                main = path.subList(0, index + 1);
            } else {
                main = path.subList(0, Math.min(floor, path.size()));
            }
            int seq = 1;
            for (String approver : main) {
                nodes.add(node(reviewId, ApprovalChainNode.MAIN_LINE, seq++, ApprovalChainNode.KIND_USER, approver));
            }
            if (level == ApprovalLevel.TOP_AUTHORITY) {
                nodes.add(node(reviewId, ApprovalChainNode.MAIN_LINE, seq, ApprovalChainNode.KIND_MASTER, null));
            }
        }
        for (ParallelLine line : parallelLines == null ? List.<ParallelLine>of() : parallelLines) {
            nodes.addAll(parallelNodes(reviewId, line, initiatedBy, beneficiaryId));
        }
        return nodes;
    }

    /** 自 start 向上的直接上级序列（不含 start；跳过申请人与直接受益人；无上级或成环即到顶）。 */
    List<String> superiorPath(String start, String initiatedBy, String beneficiaryId) {
        List<String> path = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        seen.add(start);
        String current = start;
        for (int depth = 0; depth < MAX_DEPTH; depth++) {
            Optional<String> superior = current == null ? Optional.empty() : repository.findDirectSuperior(current);
            if (superior.isEmpty() || !seen.add(superior.get())) {
                break;
            }
            current = superior.get();
            if (!Objects.equals(current, initiatedBy) && !Objects.equals(current, beneficiaryId)) {
                path.add(current);
            }
        }
        return path;
    }

    /** 主线由上级链生成，不能用同名平行线补出主线节点。 */
    public static String requireParallelLineCode(String lineCode, String field) {
        String code = requireText(lineCode, field);
        if (ApprovalChainNode.MAIN_LINE.equals(code)) {
            throw ApiException.badRequest("APPROVAL_LINE_CODE_RESERVED", "main 是审批主线专用编码，请为平行审批线使用其他编码");
        }
        return code;
    }

    private List<ApprovalChainNode> parallelNodes(String reviewId, ParallelLine line, String initiatedBy, String beneficiaryId) {
        String code = requireParallelLineCode(line == null ? null : line.lineCode(), "line_code");
        SupervisorReviewRepository.ApprovalLine settings = (MERCHANT_FINANCE_LINE.equals(code)
                ? Optional.of(new SupervisorReviewRepository.ApprovalLine(code, "商户财务复核", 0, null, "active")) : repository.findApprovalLine(code))
                .filter(l -> "active".equalsIgnoreCase(l.status()))
                .orElseThrow(() -> ApiException.badRequest("APPROVAL_LINE_NOT_CONFIGURED", "平行审批线未配置或已停用：" + code));
        String finalId = requireText(line.finalApproverId(), "final_approver_id");
        List<String> chain;
        if (settings.entryUserId() == null || settings.entryUserId().isBlank()) {
            chain = List.of(finalId);
        } else {
            List<String> candidates = new ArrayList<>();
            candidates.add(settings.entryUserId());
            candidates.addAll(superiorPath(settings.entryUserId(), null, null));
            int end = candidates.indexOf(finalId);
            if (end < 0) {
                throw ApiException.badRequest("FINAL_APPROVER_NOT_IN_CHAIN", "该线最终审批人不在起点人的直接上级链上：" + code);
            }
            chain = candidates.subList(0, end + 1);
        }
        List<ApprovalChainNode> nodes = new ArrayList<>();
        int seq = 1;
        for (String approver : chain) {
            if (approver.equals(initiatedBy) || approver.equals(beneficiaryId)) {
                continue;
            }
            int rank = authorizationService.levelRankOf(approver);
            if (rank > 0 && rank < settings.minStartRank()) {
                continue; // 低于该线预设最低起点层级的不生成节点
            }
            nodes.add(node(reviewId, code, seq++, ApprovalChainNode.KIND_USER, approver));
        }
        if (nodes.isEmpty()) {
            throw ApiException.badRequest("APPROVAL_LINE_EMPTY", "平行审批线无可用节点：" + code);
        }
        return nodes;
    }

    /** 每条线当前待裁决的节点（该线序号最小的 pending 节点）。 */
    public static List<ApprovalChainNode> currentNodes(List<ApprovalChainNode> nodes) {
        Map<String, ApprovalChainNode> current = new LinkedHashMap<>();
        for (ApprovalChainNode node : nodes) {
            if (node.pending()) {
                current.merge(node.lineCode(), node, (a, b) -> a.seq() <= b.seq() ? a : b);
            }
        }
        return new ArrayList<>(current.values());
    }

    /** 轮到最高权限：主线走到他那一步，且各部门平行线都已通过。 */
    public static boolean masterTurn(List<ApprovalChainNode> nodes) {
        return currentNodes(nodes).stream().anyMatch(node -> ApprovalChainNode.KIND_MASTER.equals(node.approverKind()))
                && nodes.stream().allMatch(node -> ApprovalChainNode.MAIN_LINE.equals(node.lineCode())
                        || ApprovalChainNode.APPROVED.equals(node.status()));
    }

    /** 主线与各平行线全部节点通过（PGM-1.7.1「全部通过……才生效」）。 */
    public static boolean allApproved(List<ApprovalChainNode> nodes) {
        return !nodes.isEmpty() && nodes.stream().allMatch(node -> ApprovalChainNode.APPROVED.equals(node.status()));
    }

    private static ApprovalChainNode node(String reviewId, String lineCode, int seq, String kind, String approverId) {
        return new ApprovalChainNode("node_" + UUID.randomUUID(), reviewId, lineCode, seq, kind, approverId,
                ApprovalChainNode.PENDING, null, null, null, null, 0, null);
    }
}
