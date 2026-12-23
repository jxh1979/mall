package com.complex.platform.access.staff;

// 文件版本：V0.02

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.MerchantOwnerAccounts;
import com.complex.platform.governance.chain.ApprovalChainNode;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.ticketing.TicketDomainCompanyPort;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;

/** 人事会签只读取员工部门配置；随单传入的会签人不能改变路由。 */
@Service
public class StaffHrRoutingService {
    private static final String APPROVE_PERMISSION = "governance.supervisor_review.approve";
    private final SupervisorReviewRepository reviews;
    private final AccessRepository access;
    private final AuthorizationService authorization;
    private final MerchantOwnerAccounts owners;
    private final TicketDomainCompanyPort domains;
    private final JdbcStaffRepository staff;

    public StaffHrRoutingService(SupervisorReviewRepository reviews, AccessRepository access,
            AuthorizationService authorization, MerchantOwnerAccounts owners, TicketDomainCompanyPort domains, JdbcStaffRepository staff) {
        this.reviews = reviews;
        this.access = access;
        this.authorization = authorization;
        this.owners = owners;
        this.domains = domains;
        this.staff = staff;
    }

    public Optional<String> resolve(String employeeId, String initiatorId) {
        return reviews.findDepartmentHrApprover(employeeId)
                .filter(hr -> eligible(hr, employeeId, initiatorId));
    }

    public boolean eligible(String approverId, String employeeId, String initiatorId) {
        if (approverId == null || approverId.equals(employeeId) || approverId.equals(initiatorId)) return false;
        return canReviewEmployee(approverId, employeeId, StaffApprovalService.HR_PERMISSION);
    }

    public boolean canReviewEmployee(String approverId, String employeeId, String permission) {
        var approver = access.findUserById(approverId).filter(user -> "active".equals(user.status())).orElse(null);
        var employee = access.findUserById(employeeId).orElse(null);
        if (approver == null || employee == null) return false;
        var actor = new AccessActor(approver.id(), approver.username(), approver.accountType(),
                approver.organizationId(), approver.merchantId(), approver.status());
        if (authorization.isMasterAuthority(actor)) return true;
        if (!authorization.holdsPermissionViaRole(approverId, permission)) return false;
        if (approver.merchantId() != null && !approver.merchantId().isBlank()
                && !approver.merchantId().equals(employee.merchantId())) return false;
        return authorization.canReachUser(actor, employee, permission);
    }

    /** 第 830 条：商户老板、最高权限不设上级，上级链到这里就是到顶，不是没维护。 */
    public boolean withoutSuperior(String userId) {
        return !owners.withoutSuperiors(List.of(userId)).isEmpty();
    }

    /** 此人能不能批人事单的这个节点；主线的角色节点（规矩 74「再加域公司审批」）另须是该店所属经营域公司的人。 */
    public boolean canReviewNode(String lineCode, String approverKind, String userId, String employeeId) {
        if (!canReviewEmployee(userId, employeeId,
                SupervisorReviewService.HR_LINE.equals(lineCode) ? StaffApprovalService.HR_PERMISSION : APPROVE_PERMISSION)) return false;
        if (!ApprovalChainNode.KIND_ROLE.equals(approverKind)) return true;
        try {
            // 挂在商户名下的账号不算域公司的人：自营店员工的发薪公司就是娱乐平台公司。
            return access.findUserById(userId).filter(user -> user.merchantId() == null || user.merchantId().isBlank()).isPresent()
                    && domainCompany(employeeId).equals(domains.companyOfUser(userId));
        } catch (ApiException unresolved) {
            return false;
        }
    }

    /** 域公司里没有能批这张单的人时说明缺什么，有则为空。 */
    public Optional<String> missingDomainReviewer(String employeeId, String initiatorId) {
        String company;
        try {
            company = domainCompany(employeeId);
        } catch (ApiException unresolved) {
            return Optional.of(unresolved.getMessage());
        }
        // shortcut: 逐个平台账号判所属公司，只在老板发起人事单时跑一遍；平台账号多到成为负担时改成按公司批量取
        return access.listUsers().stream().filter(user -> (user.merchantId() == null || user.merchantId().isBlank()) && "active".equals(user.status()))
                .anyMatch(user -> !user.id().equals(initiatorId) && !user.id().equals(employeeId) && company.equals(domains.companyOfUser(user.id()))
                        && canReviewEmployee(user.id(), employeeId, APPROVE_PERMISSION)) ? Optional.empty()
                : Optional.of("本单由老板发起，须由该店所属经营域的公司审批；「" + domains.companyName(company)
                        + "」目前没有经角色持有复核审批权限、且管理范围覆盖该员工的人，请先配置");
    }

    /** 取法同员工注册审批（店所属经营域公司）；本人自助注册的，登记项目记的是公司编号，改按商户主项目取。 */
    private String domainCompany(String employeeId) {
        var profile = staff.findProfileByUserId(employeeId).filter(row -> row.merchantId() != null)
                .orElseThrow(() -> ApiException.conflict("APPROVAL_CHAIN_UNRESOLVED", "该员工没有登记所属商户，定不出由哪家经营域公司审批；请先补齐员工档案"));
        return domains.domainCompanyOfMerchant(profile.merchantId(), "company_self".equals(profile.registrationSource()) ? null : profile.projectId());
    }

    public void requireDirectSupervisor(String employeeId) {
        if (authorization.isMasterAuthority(authorization.currentActor())) return;
        if (employeeId == null || reviews.findDirectSuperior(employeeId)
                .filter(authorization.currentActor().id()::equals).isEmpty()) {
            throw ApiException.forbidden("DIRECT_SUPERVISOR_REQUIRED", "独立员工状态变更须由该员工直属领导发起");
        }
    }
}
