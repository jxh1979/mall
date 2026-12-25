package com.complex.platform.governance.review;

// 文件版本：V0.02

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AccessUser;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.EscalatedApprovalPass;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffProfileRecord;
import com.complex.platform.access.staff.StaffService;
import com.complex.platform.access.staff.dto.StaffDeviceRebindDecisionRequest;
import com.complex.platform.access.staff.dto.StaffLeaveReviewRequest;
import com.complex.platform.access.staff.dto.StaffRegistrationReviewRequest;
import com.complex.platform.amusement.AmusementGroupBookingApprovalRequest;
import com.complex.platform.amusement.AmusementService;
import com.complex.platform.bar.BarFrozenDepositService;
import com.complex.platform.bar.BarOrderItemVoidDecisionRequest;
import com.complex.platform.bar.BarOrderSuspensionService;
import com.complex.platform.bar.BarService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.customer.CustomerAccountStatusService;
import com.complex.platform.customer.StudentCertificationService;
import com.complex.platform.dealer.DealerOrderService;
import com.complex.platform.dealer.DealerReturnService;
import com.complex.platform.dealer.DealerService;
import com.complex.platform.dealer.dto.DealerCatalogDecisionRequest;
import com.complex.platform.dealer.dto.DealerOrderDecisionRequest;
import com.complex.platform.dealer.dto.DealerQuoteDecisionRequest;
import com.complex.platform.dealer.dto.DealerReturnDecisionRequest;
import com.complex.platform.dealer.dto.DealerReviewRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.facility.SiteEntryReportService;
import com.complex.platform.facility.dto.SiteEntryReportReviewRequest;
import com.complex.platform.governance.review.SingleStepApproval.Trait;
import com.complex.platform.inventory.InventoryService;
import com.complex.platform.inventory.InventoryTransferFlowService;
import com.complex.platform.inventory.dto.HighValueReviewDecisionRequest;
import com.complex.platform.inventory.dto.ReviewVarianceRequest;
import com.complex.platform.inventory.dto.SavedBottleManualPickupRequest;
import com.complex.platform.inventory.dto.SavedBottleRemedyActionRequest;
import com.complex.platform.inventory.dto.SavedBottleRenewalRequest;
import com.complex.platform.inventory.dto.TraceExceptionReviewRequest;
import com.complex.platform.inventory.dto.TransferFlowRequests;
import com.complex.platform.settlement.DistributionSchemeService;
import com.complex.platform.settlement.InternalPayDayService;
import com.complex.platform.settlement.PassPoolOverflowService;
import com.complex.platform.settlement.RetroIncentiveService;
import com.complex.platform.settlement.SettlementConfigWriteRequests.IncentiveDecisionRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroIncentiveDecisionRequest;
import com.complex.platform.ticketing.TicketingService;
import com.complex.platform.ticketing.dto.StatusChangeRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 GU 段 1182-R3（PGM:529「上一级收到后须先催办原审批人……催办后原审批人仍不处理的，上一级可以在系统中选择「催办不成功，代批」，选择时须写明是
 * 用什么方式催办的……不写明不能代批，写明后由上一级代为批准或驳回，申请人与直接受益人仍不得审批与自己相关的申请」）：把上一级的结论转给原办理方法，
 * 业务规则、状态、自审都由原方法照旧判，这里只管谁能代批、催办写没写，并在待办行与留痕里记下被催的人与催办方式。
 * 上一级多半没有原来的权限码，靠 {@link EscalatedApprovalPass} 只对这一张单放行。升级后原审批人照样能在原页面办，谁先办完算谁的。
 */
@Service
public class SingleStepApprovalService {

    private static final String BUSINESS_TYPE = "single_step_approval_todo";
    private static final int URGE_METHOD_MAX = 200;

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService authorization;
    private final AccessRepository accessRepository;
    private final JdbcStaffRepository staffRepository;
    private final AuditedOperationExecutor operations;
    private final IdempotencyService idempotency;
    private final AuditEventService audit;
    private final TicketingService ticketing;
    private final BarService bar;
    private final BarFrozenDepositService frozenDeposits;
    private final InventoryService inventory;
    private final InventoryTransferFlowService transfers;
    private final DealerService dealers;
    private final DealerOrderService dealerOrders;
    private final DealerReturnService dealerReturns;
    private final DistributionSchemeService incentives;
    private final RetroIncentiveService retroIncentives;
    private final PassPoolOverflowService poolOverflows;
    private final InternalPayDayService payDays;
    private final StaffService staff;
    private final AmusementService amusement;
    private final CustomerAccountStatusService customers;
    private final StudentCertificationService students;
    private final SiteEntryReportService siteEntries;

    public SingleStepApprovalService(NamedParameterJdbcTemplate jdbc, AuthorizationService authorization, AccessRepository accessRepository,
            JdbcStaffRepository staffRepository, AuditedOperationExecutor operations, IdempotencyService idempotency, AuditEventService audit,
            TicketingService ticketing, BarService bar, BarFrozenDepositService frozenDeposits, InventoryService inventory,
            InventoryTransferFlowService transfers, DealerService dealers, DealerOrderService dealerOrders, DealerReturnService dealerReturns,
            DistributionSchemeService incentives, RetroIncentiveService retroIncentives, PassPoolOverflowService poolOverflows,
            InternalPayDayService payDays, StaffService staff, AmusementService amusement, CustomerAccountStatusService customers,
            StudentCertificationService students, SiteEntryReportService siteEntries) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.accessRepository = accessRepository;
        this.staffRepository = staffRepository;
        this.operations = operations;
        this.idempotency = idempotency;
        this.audit = audit;
        this.ticketing = ticketing;
        this.bar = bar;
        this.frozenDeposits = frozenDeposits;
        this.inventory = inventory;
        this.transfers = transfers;
        this.dealers = dealers;
        this.dealerOrders = dealerOrders;
        this.dealerReturns = dealerReturns;
        this.incentives = incentives;
        this.retroIncentives = retroIncentives;
        this.poolOverflows = poolOverflows;
        this.payDays = payDays;
        this.staff = staff;
        this.amusement = amusement;
        this.customers = customers;
        this.students = students;
        this.siteEntries = siteEntries;
    }

    public record Person(String userId, String name) {
    }

    /** originalApprovers 已去掉看的这个人；urgeRequired 为真时须先勾催过谁、写催办方式。 */
    public record EscalatedApproval(String id, String actionType, String objectId, String parentObjectId, String step, String summary, Person applicant,
            Instant submittedAt, Instant dueAt, List<Person> originalApprovers, boolean urgeRequired, boolean canDecide, boolean canReject,
            String extraInput, String pageLabel) {
    }

    /** decision：approve 批准、reject 驳回；坏账冻结定金处置分别对应原路退回、没收。 */
    public record DecisionRequest(String idempotencyKey, String decision, String reason, List<String> urgedUserIds, String urgeMethod,
            String initialPassword, LocalDate validUntil, Boolean dealerDocumentsReviewed) {
    }

    public record Decided(String id, String actionType, String objectId, String decision, String decidedBy, Instant decidedAt) {
    }

    private record Todo(String id, SingleStepApproval kind, String objectId, String parentObjectId, String step, String projectId, String merchantId,
            String applicant, String summary, Instant submittedAt, Instant dueAt, List<String> approvers, List<String> escalatedTo, boolean closed) {

        String permission() {
            return Optional.ofNullable(kind.permission(step)).orElse(kind.masterOnly(step) ? "master_authority" : "night_duty");
        }
    }

    /** 升级给本人的未关闭待办；最高权限另看全部已过到期时刻的。 */
    public PageResponse<EscalatedApproval> list() {
        AccessActor actor = authorization.currentActor();
        boolean master = authorization.isMasterAuthority(actor);
        return operations.readPage(AuditedOperation.of("governance.escalated_approval.viewed", "governance.escalated_approval.view_failed", null,
                BUSINESS_TYPE), () -> jdbc.query("SELECT * FROM single_step_approval_todos WHERE closed_at IS NULL"
                        + " AND (:me = ANY(escalated_to) OR (:master AND due_at <= :now)) ORDER BY due_at, id",
                new MapSqlParameterSource("me", actor.id()).addValue("master", master).addValue("now", Timestamp.from(Instant.now())), this::todo).stream()
                .map(todo -> view(todo, actor.id(), master)).toList(),
                rows -> Map.of("object_ids", rows.stream().map(EscalatedApproval::objectId).toList()));
    }

    private EscalatedApproval view(Todo todo, String me, boolean master) {
        List<Person> originals = todo.approvers().stream().filter(user -> !user.equals(me)).map(this::person).toList();
        return new EscalatedApproval(todo.id(), todo.kind().actionType(), todo.objectId(), todo.parentObjectId(), todo.step(), todo.summary(),
                todo.applicant() == null ? null : person(todo.applicant()), todo.submittedAt(), todo.dueAt(), originals, !master && !originals.isEmpty(),
                !todo.kind().masterOnly(todo.step()), !todo.kind().has(Trait.APPROVE_ONLY), todo.kind().extraInput(), todo.kind().page());
    }

    public Decided decide(String todoId, DecisionRequest request) {
        AccessActor actor = authorization.currentActor();
        boolean master = authorization.isMasterAuthority(actor);
        Optional<Todo> found = find(todoId, "");
        String permission = found.map(Todo::permission).orElse(null);
        return operations.recordingFailure("governance.escalated_approval.decide_failed", permission, BUSINESS_TYPE, todoId, request.idempotencyKey(), () -> {
            Todo seen = found.orElseThrow(() -> ApiException.notFound("ESCALATED_APPROVAL_NOT_FOUND", "超时待批的单据不存在"));
            // 范围闸在幂等之前（同一请求编号重放也要再过）
            if (!master && !seen.escalatedTo().contains(actor.id())) {
                throw ApiException.forbidden("ESCALATED_APPROVAL_NOT_YOURS", "这张单没有升级给您，不能代批");
            }
            return idempotency.execute("decideEscalatedApproval:" + todoId, request.idempotencyKey(), request,
                    () -> takeOver(actor, master, permission, request, find(todoId, " FOR UPDATE").orElseThrow()), Decided.class);
        });
    }

    private Decided takeOver(AccessActor actor, boolean master, String permission, DecisionRequest request, Todo todo) {
        SingleStepApproval kind = todo.kind();
        if (todo.closed()) {
            throw ApiException.conflict("ESCALATED_APPROVAL_ALREADY_HANDLED", "这张单已经处理过了");
        }
        if (kind.masterOnly(todo.step())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "这类单只能由最高权限本人到「" + kind.page() + "」办理");
        }
        boolean approve = "approve".equals(request.decision());
        if (!approve && (!"reject".equals(request.decision()) || kind.has(Trait.APPROVE_ONLY))) {
            throw ApiException.badRequest("VALIDATION_FAILED", kind.has(Trait.APPROVE_ONLY) ? "这类单只有批准，没有驳回" : "结论须为批准或驳回");
        }
        List<String> originals = todo.approvers().stream().filter(user -> !user.equals(actor.id())).toList();
        List<String> urged = request.urgedUserIds() == null ? List.of() : request.urgedUserIds().stream().distinct().toList();
        String method = request.urgeMethod() == null ? "" : request.urgeMethod().trim();
        if (!originals.containsAll(urged)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "催办的人须在原审批人之中");
        }
        if (method.length() > URGE_METHOD_MAX) {
            throw ApiException.badRequest("VALIDATION_FAILED", "催办方式最长 " + URGE_METHOD_MAX + " 个字");
        }
        if (method.isEmpty() != urged.isEmpty() || (urged.isEmpty() && !master && !originals.isEmpty())) {
            throw ApiException.badRequest("URGE_METHOD_REQUIRED", "代批前须勾选催过的原审批人并写明催办方式");
        }
        new EscalatedApprovalPass(actor.id(), permission, todo.projectId(), todo.merchantId())
                .during(() -> handle(todo, approve, request, actor.id()));
        Instant now = Instant.now();
        jdbc.update("""
                UPDATE single_step_approval_todos SET decided_by = :by, decision = :decision, decided_at = :now, closed_at = :now,
                       urged_user_ids = string_to_array(:urged, ','), urge_method = NULLIF(:method, '')
                 WHERE id = :id""", new MapSqlParameterSource("id", todo.id()).addValue("by", actor.id()).addValue("decision", request.decision())
                .addValue("now", Timestamp.from(now)).addValue("urged", String.join(",", urged)).addValue("method", method));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action_type", kind.actionType());
        detail.put("object_id", todo.objectId());
        detail.put("step", todo.step());
        detail.put("decision", request.decision());
        detail.put("reason", request.reason() == null ? "" : request.reason().trim()); // 有几类原办理方法不存意见，只在这里查得到
        detail.put("urged", urged.stream().map(this::person).toList());
        detail.put("urge_method", method);
        audit.recordSuccess("governance.escalated_approval.decided", permission, BUSINESS_TYPE, todo.id(), null, request.idempotencyKey(), detail);
        return new Decided(todo.id(), kind.actionType(), todo.objectId(), request.decision(), actor.id(), now);
    }

    /** 逐类转给原来的办理方法，同一请求编号传进去；各方法的批准、驳回用词不同，逐类写对。 */
    private Object handle(Todo todo, boolean approve, DecisionRequest request, String actorId) {
        String key = request.idempotencyKey();
        String id = todo.objectId();
        String reason = request.reason();
        String decision = request.decision();
        String decided = approve ? "approved" : "rejected";
        String role = todo.step().isEmpty() ? null : todo.step();
        var statusRequest = new StatusChangeRequest(key, decision, reason, null);
        return switch (todo.kind()) {
            case TICKET_REFUND -> approve ? ticketing.approveTicketRefund(id, statusRequest) : ticketing.rejectTicketRefund(id, statusRequest);
            case TICKET_SAFETY -> approve ? ticketing.approveTicketSafetyEvent(id, statusRequest) : ticketing.rejectTicketSafetyEvent(id, statusRequest);
            case BAR_ITEM_VOID -> bar.decideOrderItemVoid(id, new BarOrderItemVoidDecisionRequest(key, decided, reason));
            case BAR_SUSPENSION_CANCEL -> bar.decideSuspensionCancel(id, new BarOrderSuspensionService.CancelDecisionRequest(key, decision, reason));
            case FROZEN_DEPOSIT -> frozenDeposits.decide(id, new BarFrozenDepositService.DecisionRequest(key, approve ? "refund" : "forfeit", reason));
            case SAVED_BOTTLE_REMEDY -> inventory.approveSavedBottleRemedy(id,
                    new SavedBottleRemedyActionRequest(key, reason, role, reason, null, null));
            case HIGH_VALUE_REVIEW -> inventory.reviewHighValue(id, new HighValueReviewDecisionRequest(key, decided, reason, role));
            case STOCKTAKE_VARIANCE -> inventory.reviewVariance(todo.parentObjectId(), id, new ReviewVarianceRequest(key, decided, reason));
            case TRANSFER_DISPOSITION -> transfers.reviewDisposition(todo.parentObjectId(), id,
                    new TransferFlowRequests.SupplierReview(key, decided, reason));
            case TRANSFER_SUPPLY -> transfers.supplierReview(id, new TransferFlowRequests.SupplierReview(key, decided, reason));
            case SAVED_BOTTLE_RENEWAL -> inventory.reviewSavedBottleRenewal(id, new SavedBottleRenewalRequest(key, reason, null, decision, reason));
            case MANUAL_PICKUP -> inventory.reviewManualPickup(id, new SavedBottleManualPickupRequest(key, reason, null, reason));
            case HANDOVER_EXCEPTION -> inventory.reviewException(id, new TraceExceptionReviewRequest(key, decided, reason));
            case DEALER_CATALOG -> dealers.decideCatalog(id, new DealerCatalogDecisionRequest(key, decision, reason));
            case DEALER_QUOTE -> dealers.decideQuote(id, new DealerQuoteDecisionRequest(key, decision, reason));
            case DEALER_ORDER -> dealerOrders.reviewOrder(id, new DealerOrderDecisionRequest(key, decision, reason));
            case DEALER_ORDER_CANCEL -> dealerOrders.decideCancel(id, new DealerOrderDecisionRequest(key, decision, reason));
            case DEALER_RETURN -> dealerReturns.decideReturn(id, new DealerReturnDecisionRequest(key, decision, reason));
            case DEALER_ADMISSION -> {
                Boolean read = request.dealerDocumentsReviewed();
                yield dealers.reviewDealer(id, new DealerReviewRequest(key, decision, read, read, read, read, reason));
            }
            case INCENTIVE -> incentives.decideIncentive(id, approve, new IncentiveDecisionRequest(key, reason), actorId);
            case RETRO_INCENTIVE -> retroIncentives.decide(id, approve, new RetroIncentiveDecisionRequest(key, reason), actorId);
            case PASS_POOL_OVERFLOW -> poolOverflows.decide(id, approve, new RetroIncentiveDecisionRequest(key, reason), actorId);
            case INTERNAL_PAY_DAY -> payDays.decide(id, new InternalPayDayService.DecisionRequest(key, decision));
            case STAFF_LEAVE -> staff.reviewLeave(id, new StaffLeaveReviewRequest(key, decision, reason));
            case STAFF_LEAVE_REVOKE -> staff.revokeLeave(id, new StaffLeaveReviewRequest(key, decision, reason));
            case STAFF_REGISTRATION -> staff.reviewRegistration(id,
                    new StaffRegistrationReviewRequest(key, reason, decision, approve ? null : reason, request.initialPassword()));
            case STAFF_DEVICE_REBIND -> staff.approveRebind(id, new StaffDeviceRebindDecisionRequest(key, reason));
            case GROUP_BOOKING -> amusement.approveGroupBooking(id, new AmusementGroupBookingApprovalRequest(key, reason, null));
            case AMUSEMENT_REOPEN -> amusement.approveReopen(id, statusRequest);
            case CUSTOMER_BLACKLIST -> approve ? customers.approveBlacklistRequest(id, key) : customers.rejectBlacklistRequest(id, key);
            case STUDENT_CERTIFICATION -> approve ? students.approve(id, new StudentCertificationService.ApproveRequest(key, request.validUntil()))
                    : students.reject(id, new StudentCertificationService.RejectRequest(key, reason));
            case SITE_ENTRY -> siteEntries.review(id, new SiteEntryReportReviewRequest(decision, reason, key));
            case DIVIDEND_STATEMENT, DATA_CLEANUP, ENTITY_DELETE -> throw new IllegalStateException("只认最高权限的类不在这里办");
        };
    }

    private Optional<Todo> find(String todoId, String lock) {
        return jdbc.query("SELECT * FROM single_step_approval_todos WHERE id = :id" + lock, Map.of("id", todoId), this::todo).stream().findFirst();
    }

    /** 姓名取员工档案，没有档案的取登录名。 */
    private Person person(String userId) {
        return new Person(userId, staffRepository.findProfileByUserId(userId).map(StaffProfileRecord::name)
                .or(() -> accessRepository.findUserById(userId).map(AccessUser::username)).orElse(userId));
    }

    private Todo todo(ResultSet rs, int row) throws SQLException {
        return new Todo(rs.getString("id"), SingleStepApproval.of(rs.getString("action_type")).orElseThrow(), rs.getString("object_id"),
                rs.getString("parent_object_id"), rs.getString("step"), rs.getString("project_id"), rs.getString("merchant_id"),
                rs.getString("applicant_user_id"), rs.getString("summary"), rs.getTimestamp("submitted_at").toInstant(),
                rs.getTimestamp("due_at").toInstant(), List.of((String[]) rs.getArray("approver_user_ids").getArray()),
                List.of((String[]) rs.getArray("escalated_to").getArray()), rs.getTimestamp("closed_at") != null);
    }
}
