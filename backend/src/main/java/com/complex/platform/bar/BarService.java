package com.complex.platform.bar;

// 文件版本：V0.27

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.PageResponse;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import com.complex.platform.finance.PaymentIntentRecord;
import com.complex.platform.finance.dto.PaymentIntentRequest;
import com.complex.platform.ticketing.dto.VerificationRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.requireText;

@Service
public class BarService {

    private final BarRepository repository;
    private final BarOperationExecutor operations;
    private final BarBillingService billingService;
    private final BarShiftService shiftService;
    private final BarTableSessionService tableSessionService;
    private final BarOrderService orderService;
    private final BarEntryService entryService;
    private final AuthorizationService authorizationService;
    // 第十八批 K 段 95-R2：来源与销售的事后改派共用销售归属补录的台账、结清判定、在岗校验与写入（字段注入免改构造点；
    // 控制器切片测试的上下文没有该组件，同 BarTableSessionService 的可选字段注入）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarSessionSalesBackfillTarget salesAttribution;
    // 第十八批 N 段第 123 条 123-R2：敏感操作定位闸（字段注入免改构造点；单测未注入即不查）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.gate.SensitiveLocationGuard locationGuard;
    // 第十八批 DE 段第 461 条 461-R1：卡座、开台会话、订台三张清单对不挂商户的项目侧账号按可触及项目列出（字段注入免改构造点；
    // 直接构造的单测未注入即照旧按商户范围）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarProjectReadScope projectReads;
    // 第十八批 ED 段第 640 条：班次列表带收银员姓名（字段注入免改构造点；未注入即不填）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.evidence.AuditDisplayNames displayNames;
    // 第十八批 EI 段 739-R1：开台带首单时经代理调 createOrder，下单自己的能力闸照常过（字段注入免改构造点；直接构造的单测未注入即直调）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<BarService> self;

    public BarService(
            BarRepository repository,
            BarOperationExecutor operations,
            BarBillingService billingService,
            BarShiftService shiftService,
            BarTableSessionService tableSessionService,
            BarOrderService orderService,
            BarEntryService entryService,
            AuthorizationService authorizationService
    ) {
        this.repository = repository;
        this.operations = operations;
        this.billingService = billingService;
        this.shiftService = shiftService;
        this.tableSessionService = tableSessionService;
        this.orderService = orderService;
        this.entryService = entryService;
        this.authorizationService = authorizationService;
    }


    /** 提成行的收款账单与原账单是同一张订单的（没合到别桌去收）。 */
    private static boolean ownTable(Map<String, String> orderByBill, BarCommissionCalculationRecord commission) {
        return orderByBill.get(commission.sourceBillId()).equals(orderByBill.get(commission.billId()));
    }

    public PageResponse<BarOrderView> listOrders() {
        return operations.readPage(
                BarReadOperation.LIST_ORDERS,
                () -> {
                    // 18T 复核修复⑤（照 142-R3 listShifts）：非平台管理员、无商户号的项目侧账号（如项目财务）按订单列表入口码可触及的项目列订单，
                    // 与同页挂起订单风险看板的项目口径一致；商户账号、平台管理员读法不改。
                    // 第十八批 AY 段第 344 条 344-R1（第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；BSM:576）：最高权限不走项目侧分支、看全部酒吧订单。
                    var actor = authorizationService.currentActor();
                    List<BarOrderRecord> orders = !authorizationService.isPlatformAdmin(actor)
                            && authorizationService.currentMerchantIdQuietly().isEmpty() && !isMaster()
                            ? repository.listOrdersInProjects(authorizationService
                                    .projectReach(actor, BarReadOperation.LIST_ORDERS.permissionCode()).organizationIds())
                            : repository.listOrders(listScope());
                    if (orders.isEmpty()) {
                        return List.of();
                    }
                    // 一次批量取回这些订单的账单并按订单分组为摘要（最新在前），避免 N+1；供前端账单列/结算/提成定位账单。
                    List<BarBillRecord> bills = repository
                            .listBillsByOrderIds(orders.stream().map(BarOrderRecord::id).toList());
                    // G/V349：再一次批量取回这些账单的提成台账，把【真实落库费率/提成额】随摘要带出——
                    // 后台提成页/订单页此前把 15%/10% 写死在页面文案里，配置中心改成 20% 后页面仍显示 15%，
                    // 对账时页面与台账对不上。改为页面只显示台账里真有的那个数（没计提就显示未计提）。
                    // 第 1106 条：收款账单只显示自己这桌的提成；合到别桌收款的，显示在自己那张原账单上，作废的不带。
                    Map<String, String> orderByBill = bills.stream().collect(Collectors.toMap(BarBillRecord::id, BarBillRecord::orderId));
                    Map<String, List<BarCommissionCalculationRecord>> commissionsByBill = repository.listCommissionsByBillIds(List.copyOf(orderByBill.keySet()))
                            .stream()
                            .filter(c -> orderByBill.containsKey(c.sourceBillId()))
                            .filter(c -> ownTable(orderByBill, c) || !List.of("void", "cancelled").contains(c.status()))
                            .collect(Collectors.groupingBy(c -> ownTable(orderByBill, c) ? c.billId() : c.sourceBillId()));
                    Map<String, List<BarBillSummary>> billsByOrder = bills.stream()
                            .collect(Collectors.groupingBy(
                                    BarBillRecord::orderId,
                                    Collectors.mapping(
                                            bill -> {
                                                List<BarCommissionCalculationRecord> commissions = commissionsByBill.getOrDefault(bill.id(), List.of());
                                                return new BarBillSummary(
                                                        bill.id(), bill.billNo(), bill.paymentStatus(),
                                                        bill.salesRoleType(),
                                                        commissions.isEmpty() ? null : commissions.getFirst().commissionRateBp(),
                                                        commissions.isEmpty() ? null : commissions.stream()
                                                                .mapToLong(BarCommissionCalculationRecord::commissionAmountCent).sum(),
                                                        bill.payableAmountCent(), bill.paidAmountCent(), bill.tipAmountCent(),
                                                        // 第十八批 AY 段第 342 条 342-R1：已结账单在所在开台会话仍开台且有差额时也带差额（另开补足账单收取）。
                                                        // ponytail: 已结账单逐张查会话，订单量大时改批量取。
                                                        "settled".equals(bill.settlementStatus()) ? BarMinSpend.openSessionGapCent(repository, bill)
                                                                : java.util.Set.of("merged", "void").contains(bill.settlementStatus())
                                                                ? null : BarMinSpend.gapCent(repository, bill));
                                            },
                                            Collectors.toList())));
                    // 第十八批 T 段第 157 条 157-R2：带出台位类型（只有包厢能挂起）与本单挂起状态、金额。
                    Map<String, BarOrderSuspensionService.Suspension> suspended = suspensions == null ? Map.of()
                            : suspensions.byOrderIds(orders.stream().map(BarOrderRecord::id).toList());
                    Map<String, java.time.Instant> escalated = suspensions == null ? Map.of()
                            : suspensions.unpaidCloseEscalatedAt(orders.stream().map(BarOrderRecord::id).toList());
                    Map<String, String> tableTypes = new java.util.HashMap<>();
                    return orders.stream()
                            .map(order -> BarOrderView.of(order, billsByOrder.getOrDefault(order.id(), List.of()),
                                    repository.listOrderItems(order.id()),
                                    order.tableId() == null ? null : tableTypes.computeIfAbsent(order.tableId(),
                                            table -> repository.findTableById(table).map(BarTableRecord::tableType).orElse(null)),
                                    suspended.get(order.id()), escalated.get(order.id())))
                            .toList();
                }
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.order.create")
    @Transactional
    public BarOrderRecord createOrder(BarOrderRequest request) {
        return operations.executeWrite(
                "createBarOrder",
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderRecord.class,
                BarWriteOperation.CREATE_ORDER,
                () -> orderService.createOrder(request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.order.create")
    @Transactional
    public BarOrderRecord placeScanOrder(String sessionId, BarOrderRequest request) {
        String id = operations.requireText(sessionId, "session_id");
        return operations.executeWrite(
                "placeBarScanOrder",
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderRecord.class,
                BarWriteOperation.SCAN_ORDER,
                () -> orderService.placeScanOrder(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.order.create")
    @Transactional
    public BarBillRecord createOrderBill(String orderId, BarOrderBillCreateRequest request) {
        String id = operations.requireText(orderId, "order_id");
        // 第十八批 AK 段第 222 条 222-R1（PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」）：本单的消费都已有账单在收的（第 1108 条），
        // 按订单认出重复提交（后台成功后再点会换新请求编号），返回已开出的那张并提示已完成。放在幂等层之前：幂等层里执行过动作的请求
        // 不算重复提交（IdempotentReplayContext#markExecuted），在其内标记不生效。
        java.util.Optional<BarBillRecord> issued = billingService.issuedBill(id);
        if (issued.isPresent()) {
            com.complex.platform.common.idempotency.IdempotentReplayContext.markCurrentReplayed();
            return issued.get();
        }
        return operations.executeWrite(
                "createBarOrderBill:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillRecord.class,
                BarWriteOperation.CREATE_ORDER_BILL,
                () -> billingService.createBill(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.order.create")
    @Transactional
    public BarOrderRecord deliverOrder(String orderId, BarOrderDeliveryRequest request) {
        String id = operations.requireText(orderId, "order_id");
        return operations.executeWrite(
                "deliverBarOrder:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderRecord.class,
                BarWriteOperation.DELIVER_ORDER,
                () -> orderService.deliverOrder(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.order.create")
    @Transactional
    public BarOrderItemRecord addOrderItem(String orderId, BarOrderRequest request) {
        String id = operations.requireText(orderId, "order_id");
        return operations.executeWrite(
                "addBarOrderItem:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderItemRecord.class,
                BarWriteOperation.ADD_ORDER_ITEM,
                () -> orderService.addOrderItem(id, request)
        );
    }

    /**
     * V345（BAR-VOID-A1）退酒审批队列：按状态列出退菜退酒申请；orderId 非空则只看该订单。
     * 商户 scope 由仓储层下沉为 SQL 谓词（跨商户不可见）。
     */
    public PageResponse<BarOrderItemVoidRecord> listOrderItemVoids(String orderId, String status) {
        String normalizedStatus = status == null || status.isBlank() ? "pending" : status.trim();
        String normalizedOrderId = orderId == null || orderId.isBlank() ? null : orderId.trim();
        // 第十八批 AY 段第 344 条 344-R1（第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；BSM:576）：最高权限看全部酒吧的退菜退酒申请。
        return operations.readPage(
                BarReadOperation.LIST_ORDER_ITEM_VOIDS,
                () -> normalizedOrderId == null
                        ? repository.listOrderItemVoidsByStatus(
                                listScope(), normalizedStatus)
                        : repository.listOrderItemVoids(normalizedOrderId).stream()
                                .filter(v -> normalizedStatus.equals(v.status()))
                                .filter(v -> listScope()
                                        .map(scope -> scope.equals(v.merchantId())).orElse(true))
                                .toList()
        );
    }

    public PageResponse<BarProductionTicketRecord> listProductionTickets() {
        return operations.readPage(
                BarReadOperation.LIST_PRODUCTION_TICKETS,
                () -> repository.listProductionTickets(listScope())
        );
    }

    public PageResponse<BarProductionTicketEventRecord> listProductionTicketEvents(String ticketId) {
        String id = operations.requireText(ticketId, "ticket_id");
        return operations.readPage(
                BarReadOperation.LIST_PRODUCTION_TICKET_EVENTS,
                () -> repository.listProductionTicketEvents(id)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.production_ticket.manage")
    @Transactional
    public BarProductionTicketRecord transitionProductionTicket(String ticketId, BarProductionTicketTransitionRequest request) {
        String id = operations.requireText(ticketId, "ticket_id");
        return operations.executeWrite(
                "transitionBarProductionTicket:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarProductionTicketRecord.class,
                BarWriteOperation.TRANSITION_PRODUCTION_TICKET,
                () -> orderService.transitionProductionTicket(id, request)
        );
    }

    public PageResponse<BarProductRecord> listProducts(boolean includeArchived) {
        return operations.readPage(
                BarReadOperation.LIST_PRODUCTS,
                // V262：列表默认排除已存档商品；includeArchived=true 才带出（内存过滤，商品目录量级小）。
                // 第十八批裁决 71（第 249 条 249-R9）：最高权限看全部酒吧的商品，不按商户范围。
                () -> repository.listProducts(authorizationService.isMasterAuthority(authorizationService.currentActor())
                                ? java.util.Optional.empty() : authorizationService.currentMerchantScope()).stream()
                        .filter(p -> includeArchived || p.archivedAt() == null)
                        .toList()
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.order.create")
    @Transactional
    public BarProductRecord createProduct(BarProductRequest request) {
        return operations.executeWrite(
                "createBarProduct",
                request == null ? null : request.idempotencyKey(),
                request,
                BarProductRecord.class,
                BarWriteOperation.CREATE_PRODUCT,
                () -> orderService.createProduct(request)
        );
    }

    public PageResponse<BarReservationRecord> listReservations() {
        return listReservations(false);
    }

    /** V264：includeArchived=false（默认）排除已存档预订；true 供后台管理存档件。 */
    public PageResponse<BarReservationRecord> listReservations(boolean includeArchived) {
        return operations.readPage(
                BarReadOperation.LIST_RESERVATIONS,
                // 第十八批 DE 段第 461 条 461-R1（PGM:682「内部稽核可查看本综合体全部数据」）：外审数据时段按订台建立时刻。
                () -> projectReads == null ? repository.listReservations(listScope(), includeArchived)
                        : projectReads.list(BarReadOperation.LIST_RESERVATIONS.permissionCode(),
                                scope -> repository.listReservations(scope, includeArchived),
                                BarReservationRecord::barId, BarReservationRecord::createdAt)
        );
    }

    // ================= V264 卡座预订：存档与审批后删除 =================

    private boolean isMaster() {
        return authorizationService.isMasterAuthority(authorizationService.currentActor());
    }

    /**
     * 第十八批 AU 段第 265 条 265-R1（第十八批裁决 71「最高权限什么都能看」）：「卡座与订台」页读取的卡座、开台会话、订台、代订停用四个列表，
     * 最高权限看全部酒吧（不按商户范围）；其他人照旧按当前商户范围。
     */
    private java.util.Optional<String> listScope() {
        return isMaster() ? java.util.Optional.empty() : authorizationService.currentMerchantScope();
    }

    /** 当前操作者 id（存档/删除留痕 + 自审校验）；无鉴权上下文（测试/内部）回退 null。 */
    private String reservationActorId() {
        try {
            return authorizationService.currentActor().id();
        } catch (RuntimeException unauthenticated) {
            return null;
        }
    }

    private BarReservationRecord requireReservationInScope(String id) {
        return requireReservationInScope(id, false);
    }

    /** master=true：最高权限本人办理删除，不按商户范围取记录（第十八批 AU 段第 265 条 265-R1，同 BarPosCatalogService 酒吧目录删除）。 */
    private BarReservationRecord requireReservationInScope(String id, boolean master) {
        BarReservationRecord reservation = repository.findReservationById(operations.requireText(id, "reservation_id"))
                .orElseThrow(() -> com.complex.platform.common.api.ApiException.notFound(
                        "BAR_RESERVATION_NOT_FOUND", "订台记录不存在或已被删除"));
        (master ? java.util.Optional.<String>empty() : authorizationService.currentMerchantScope()).ifPresent(scope -> {
            if (!scope.equals(reservation.merchantId())) {
                throw com.complex.platform.common.api.ApiException.forbidden(
                        "BAR_MERCHANT_SCOPE", "该订台记录属于其他商户");
            }
        });
        return reservation;
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.manage")
    @Transactional
    public BarReservationRecord archiveReservation(String reservationId, boolean archive, String reason) {
        // 第十八批 AK 段第 248 条 248-R1（PGM:966；BSM:576）：订台存档、取消存档落成功与失败事件（越权也落失败事件），存档事件记理由。
        return operations.auditedWrite(
                archive ? BarWriteOperation.ARCHIVE_BAR_RESERVATION : BarWriteOperation.UNARCHIVE_BAR_RESERVATION,
                BarPosCatalogService.archiveDetail(archive, reason), () -> doArchiveReservation(reservationId, archive, reason));
    }

    private BarReservationRecord doArchiveReservation(String reservationId, boolean archive, String reason) {
        BarReservationRecord reservation = requireReservationInScope(reservationId);
        String r = archive ? requireText(reason, "reason") : null;
        java.time.Instant now = java.time.Instant.now();
        BarReservationRecord updated = archive
                ? reservation.withArchive(now, reservationActorId(), now)
                : reservation.withArchive(null, null, now).withDelete("none", null, null, null, now);
        BarReservationRecord saved = repository.saveReservation(updated);
        repository.setReservationArchiveReason(reservationId, r);
        return saved;
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.manage")
    @Transactional
    public BarReservationRecord requestDeleteReservation(String reservationId, BarCatalogDeleteRequest request) {
        return operations.auditedWrite(BarWriteOperation.REQUEST_DELETE_BAR_RESERVATION,
                () -> doRequestDeleteReservation(reservationId, request));
    }

    /**
     * 第十八批 AU 段第 265 条 265-R1（BSM:577「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 71）：
     * 最高权限本人发起的删除不按商户范围，落待审批后当场执行：占用检查照走，另落一条 bar.reservation.delete_approved；
     * 有占用 409 BAR_RESERVATION_IN_USE，外层事务整笔回滚。findReservationById 已滤掉删除的行，返回值在内存里构造。
     */
    private BarReservationRecord doRequestDeleteReservation(String reservationId, BarCatalogDeleteRequest request) {
        boolean master = isMaster();
        BarReservationRecord reservation = requireReservationInScope(reservationId, master);
        if (reservation.archivedAt() == null) {
            throw com.complex.platform.common.api.ApiException.badRequest(
                    "BAR_RESERVATION_NOT_ARCHIVED", "订台记录须先存档才能申请删除");
        }
        if ("pending".equals(reservation.deleteStatus())) {
            throw com.complex.platform.common.api.ApiException.conflict(
                    "BAR_RESERVATION_DELETE_ALREADY_PENDING", "已有待审批的删除申请");
        }
        java.time.Instant now = java.time.Instant.now();
        String reason = requireText(request == null ? null : request.reason(), "reason");
        BarReservationRecord saved = repository.saveReservation(reservation.withDelete("pending", reservationActorId(), now,
                reason, now));
        if (master) {
            operations.auditedWrite(BarWriteOperation.APPROVE_DELETE_BAR_RESERVATION, () -> executeReservationDelete(reservation));
            return saved.withDelete("approved", reservationActorId(), now, reason, now);
        }
        return saved;
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.approve")
    @Transactional
    public BarCatalogDeleteDecision approveDeleteReservation(String reservationId, BarCatalogDeleteApprovalRequest request) {
        return operations.auditedWrite(BarWriteOperation.APPROVE_DELETE_BAR_RESERVATION,
                () -> doApproveDeleteReservation(reservationId, request));
    }

    private BarCatalogDeleteDecision doApproveDeleteReservation(String reservationId, BarCatalogDeleteApprovalRequest request) {
        // 第十八批 AU 段第 265 条 265-R1（BSM:577「删除一律须由具备最高权限的人审批通过后执行，不设例外」）：审批只认最高权限本人。
        if (!isMaster()) {
            throw com.complex.platform.common.api.ApiException.forbidden(
                    "MASTER_APPROVAL_REQUIRED", "卡座预订删除须由最高权限本人批准");
        }
        BarReservationRecord reservation = requireReservationInScope(reservationId, true);
        if (!"pending".equals(reservation.deleteStatus())) {
            throw com.complex.platform.common.api.ApiException.badRequest(
                    "BAR_RESERVATION_DELETE_NOT_PENDING", "没有待审批的删除申请");
        }
        String decision = request == null || request.decision() == null
                ? null : request.decision().trim().toLowerCase(java.util.Locale.ROOT);
        if (!"approved".equals(decision) && !"rejected".equals(decision)) {
            throw com.complex.platform.common.api.ApiException.badRequest(
                    "VALIDATION_FAILED", "审批结论必须为通过（approved）或驳回（rejected）");
        }
        String actor = reservationActorId();
        if (actor != null && actor.equals(reservation.deleteRequestedBy())) {
            throw com.complex.platform.common.api.ApiException.forbidden(
                    "BAR_RESERVATION_SELF_APPROVE_FORBIDDEN", "删除申请的发起人不能审批自己的申请");
        }
        if ("rejected".equals(decision)) {
            repository.saveReservation(reservation.withDelete("none", null, null, null, java.time.Instant.now()));
            return new BarCatalogDeleteDecision(reservationId, "rejected", false);
        }
        return executeReservationDelete(reservation);
    }

    /** 删前查占用（BSM:577「同样带删前占用检查：还被业务在用的删不掉」），无占用即软删。 */
    private BarCatalogDeleteDecision executeReservationDelete(BarReservationRecord reservation) {
        String reservationId = reservation.id();
        // 第十八批 AU 段收尾复核（BSM:572「只要还有占用就拦住不让删」；ENUM:100「一个台位同一时刻只能存在一笔有效预留……已预留只能经取消订台、
        // 超时释放、到店开台三条路径退出」）：订台本身仍在预留中（hold_status=held 员工代订已占台、NULL 一体机待付定金）也算占用；取消与超时释放
        // 改 status=cancelled，到店开台只把 hold_status 改 released（status 仍为 reserved），后者不在此列、由下面的开台会话引用拦。
        if ("reserved".equals(reservation.status()) && !"released".equals(reservation.holdStatus())) {
            throw com.complex.platform.common.api.ApiException.conflict(
                    "BAR_RESERVATION_IN_USE", "订台仍在预留中，请先取消订台");
        }
        long refs = repository.countReservationReferences(reservationId);
        if (refs > 0) {
            throw com.complex.platform.common.api.ApiException.conflict(
                    "BAR_RESERVATION_IN_USE", "该订台记录仍被 " + refs + " 条订单/账单/调整/邀请成员引用");
        }
        repository.deleteReservation(reservationId);
        return new BarCatalogDeleteDecision(reservationId, "approved", true);
    }

    /**
     * 第十八批 N 段第 120 条 120-R3（BSM:987「支持订台下单……订台需要支付定金。」；BSM:1023「订台订单必须记录定金、订台来源、销售人员或设备来源……」）：
     * 可信终端是一体机时按一体机来源订台（定金待付、设备来源、付定金才占台，见 BarEntryService.createReservation），其余照旧按员工代订。
     * 第十八批 O 段第 128 条（BSM:1023、BSM:1611、PGM:745）：创建终端取当前请求的可信终端（没有即 web），与 BarOrderService.createOrder 同口径。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.create")
    @Transactional
    public BarReservationRecord createReservation(BarReservationRequest request) {
        String terminal = com.complex.platform.gate.TerminalIdentityHolder.trustedTerminalType("web");
        boolean kiosk = "kiosk".equals(terminal);
        return operations.executeWrite(
                "createBarReservation",
                request == null ? null : request.idempotencyKey(),
                request,
                BarReservationRecord.class,
                BarWriteOperation.CREATE_RESERVATION,
                () -> entryService.createReservation(request, null, kiosk ? "kiosk" : "staff", terminal)
        );
    }

    /** 第十八批 C 段第 15 条（BSM 第 1468 行）：代订权限停用中的经手员工（按商户范围）。 */
    public PageResponse<BarStaffBookingSuspensionRecord> listStaffBookingSuspensions() {
        return operations.readPage(
                BarReadOperation.LIST_STAFF_BOOKING_SUSPENSIONS,
                () -> repository.listStaffBookingSuspensions(listScope())
        );
    }

    /** 第十八批 C 段第 15 条（BSM 第 1468 行「……自动停用其代订权限，由店长复核后恢复」）：店长复核恢复，只限本商户。 */
    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.manage")
    @Transactional
    public BarStaffBookingSuspensionRecord restoreStaffBookingSuspension(String suspensionId,
            BarStaffBookingSuspensionRecord.RestoreRequest request) {
        String id = operations.requireText(suspensionId, "suspension_id");
        return operations.executeWrite(
                "restoreBarStaffBooking:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarStaffBookingSuspensionRecord.class,
                BarWriteOperation.RESTORE_STAFF_BOOKING,
                () -> {
                    BarStaffBookingSuspensionRecord suspension = repository.findStaffBookingSuspension(id)
                            .orElseThrow(() -> com.complex.platform.common.api.ApiException.notFound(
                                    "BAR_STAFF_BOOKING_SUSPENSION_NOT_FOUND", "代订权限停用记录不存在"));
                    authorizationService.currentMerchantScope().ifPresent(scope -> {
                        if (!scope.equals(suspension.merchantId())) {
                            throw com.complex.platform.common.api.ApiException.forbidden(
                                    "CROSS_MERCHANT_FORBIDDEN", "该停用记录属于其他商户");
                        }
                    });
                    if (!"suspended".equals(suspension.status())) {
                        throw com.complex.platform.common.api.ApiException.conflict(
                                "BAR_STAFF_BOOKING_NOT_SUSPENDED", "该员工的代订权限不在停用中");
                    }
                    return repository.saveStaffBookingSuspension(
                            suspension.restored(authorizationService.currentActor().id(), java.time.Instant.now()));
                }
        );
    }

    /** 第十八批 N 段第 123 条 123-R2：订台所属酒吧所在项目过敏感操作定位闸（查不到订台交给业务原有的报错）。 */
    private void checkReservationLocation(String operationCode, String reservationId) {
        if (locationGuard != null) {
            locationGuard.check(operationCode, () -> repository.findReservationById(reservationId).map(BarReservationRecord::barId)
                    .map(locationGuard::projectOfMerchant).orElse(null));
        }
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.manage")
    @Transactional
    public BarReservationRecord payReservationDeposit(String reservationId, BarReservationDepositActionRequest request) {
        String id = operations.requireText(reservationId, "reservation_id");
        checkReservationLocation("payBarReservationDeposit", id);
        // 第十八批 AK 段第 261 条 261-B10-R1（PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」）：一体机收款步骤每次提交都换新请求编号，
        // 没拿到结果再点时按订台认出重复提交——定金已登记的返回当前订台并提示已完成，不再记支付、收款人与占台。放在幂等层之前，理由同
        // createOrderBill（幂等层里执行过动作的请求不算重复提交，在其内标记不生效）；排在定位闸之后，范围外的订台仍由 payDeposit 拒绝并留失败痕。
        java.util.Optional<BarReservationRecord> registered = entryService.registeredDeposit(id);
        if (registered.isPresent()) {
            com.complex.platform.common.idempotency.IdempotentReplayContext.markCurrentReplayed();
            return registered.get();
        }
        return operations.executeWrite(
                "payBarReservationDeposit:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarReservationRecord.class,
                BarWriteOperation.PAY_RESERVATION_DEPOSIT,
                () -> entryService.payDeposit(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.manage")
    @Transactional
    public BarReservationRecord checkInReservationDeposit(String reservationId, BarReservationDepositActionRequest request) {
        String id = operations.requireText(reservationId, "reservation_id");
        return operations.executeWrite(
                "checkInBarReservationDeposit:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarReservationRecord.class,
                BarWriteOperation.CHECK_IN_RESERVATION_DEPOSIT,
                () -> entryService.checkInDeposit(id, request)
        );
    }

    /**
     * 第十八批 AK 段第 230 条 230-R1（BSM:1058「已预留只能经取消订台、超时释放、到店开台三条路径退出；店长及以上可人工取消预留，必须填原因并留痕。」；
     * PGM:966「所有有过程的业务动作都必须留痕」）：人工取消订台用单独的权限码（V626，由运营分配给店长及以上角色）；商户闸在幂等之前；
     * 成功留痕带取消原因与是否按爽约。超时释放走作业（BarEntryService.expireOverdue），不经此入口。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.cancel")
    @Transactional
    public BarReservationRecord cancelReservation(String reservationId, BarReservationCancelRequest request) {
        String id = operations.requireText(reservationId, "reservation_id");
        requireReservationInScope(id);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("reason", request == null || request.reason() == null ? "" : request.reason().trim());
        detail.put("no_show", request != null && Boolean.TRUE.equals(request.noShow()));
        return operations.executeWrite(
                "cancelBarReservation:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarReservationRecord.class,
                BarWriteOperation.CANCEL_RESERVATION,
                detail,
                () -> entryService.cancelReservation(id, request)
        );
    }

    /** 第 1058 条 1058-R4（BSM「上线前必须指定的工作」：「订台定金规则」）：这家酒吧的现行规则；同一适用范围只回最新一条，与定金取用口径一致。 */
    public PageResponse<BarDepositRuleRecord> listDepositRules(String barId) {
        return operations.readPage(BarReadOperation.LIST_DEPOSIT_RULES, () -> {
            requireDepositRuleBar(barId, BarReadOperation.LIST_DEPOSIT_RULES.permissionCode());
            var scopes = new java.util.HashSet<String>();
            return repository.listDepositRules(barId).stream()
                    .filter(rule -> scopes.add("bar".equals(rule.scopeType()) ? "bar" : rule.scopeId())).toList();
        });
    }

    private void requireDepositRuleBar(String barId, String permission) {
        String bar = operations.requireText(barId, "bar_id");
        if (projectReads != null) {
            projectReads.requireBar(bar, bar, permission);
        }
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.deposit_rule.manage")
    @Transactional
    public BarDepositRuleRecord createDepositRule(BarDepositRuleRequest request) {
        return operations.executeWrite(
                "createBarDepositRule",
                request == null ? null : request.idempotencyKey(),
                request,
                BarDepositRuleRecord.class,
                BarWriteOperation.CREATE_DEPOSIT_RULE,
                () -> {
                    requireDepositRuleBar(request.barId(), BarWriteOperation.CREATE_DEPOSIT_RULE.permissionCode());
                    return entryService.createDepositRule(request);
                }
        );
    }

    // ── V155 订卡邀请函 ───────────────────────────────────────────────────────
    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.invitation.manage")
    @Transactional
    public BarReservationInvitationRecord issueReservationInvitation(String reservationId, BarInvitationActionRequest request) {
        String id = operations.requireText(reservationId, "reservation_id");
        return operations.executeWrite(
                "issueBarReservationInvitation:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarReservationInvitationRecord.class,
                BarWriteOperation.ISSUE_INVITATION,
                () -> entryService.issueInvitation(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.reservation.invitation.manage")
    @Transactional
    public BarReservationInvitationRecord revokeReservationInvitation(String reservationId, BarInvitationActionRequest request) {
        String id = operations.requireText(reservationId, "reservation_id");
        return operations.executeWrite(
                "revokeBarReservationInvitation:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarReservationInvitationRecord.class,
                BarWriteOperation.REVOKE_INVITATION,
                () -> entryService.revokeInvitation(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table.guest_checkin")
    @Transactional
    public BarReservationInvitationMemberRecord verifyReservationInvitationEntry(String reservationId, VerificationRequest request) {
        String id = operations.requireText(reservationId, "reservation_id");
        checkReservationLocation("verifyBarReservationInvitationEntry", id);
        return operations.executeWrite(
                "verifyBarReservationInvitationEntry:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarReservationInvitationMemberRecord.class,
                BarWriteOperation.ENTER_INVITATION,
                () -> entryService.verifyInvitationEntry(id, request)
        );
    }

    /** 读：邀请函视图（含成员明细）；权限由控制器 requirePermission(bar.reservation.view) 把关。 */
    public BarReservationInvitationRecord getReservationInvitation(String reservationId) {
        return entryService.getInvitation(operations.requireText(reservationId, "reservation_id"));
    }

    /** BYOD 一期(2026-07-02):员工自有手机帮客人订位——空位视图=桌位+活跃预订(近4小时起,未取消)占用标记。 */
    public PageResponse<BarTableAvailabilityRecord> listTableAvailability() {
        return operations.readPage(
                BarReadOperation.LIST_TABLE_AVAILABILITY,
                () -> {
                    Map<String, String> reserved = repository.listActiveReservedTableIds();
                    List<BarTableRecord> tables = repository.listTables(listScope());
                    // 第 1344 条 1344-R1（PGM:287）：平板选桌、一体机订台按名称显示酒吧。
                    Map<String, String> bars = displayNames == null ? Map.of()
                            : displayNames.merchantNames(tables.stream().map(BarTableRecord::barId).collect(Collectors.toSet()));
                    return tables.stream()
                            .map(table -> new BarTableAvailabilityRecord(table.id(), table.barId(), bars.get(table.barId()), table.tableCode(),
                                    table.tableName(), table.tableType(), table.capacity(), table.minConsumptionCent(),
                                    table.status(), reserved.containsKey(table.id()), reserved.get(table.id())))
                            .toList();
                }
        );
    }

    public PageResponse<BarTableRecord> listTables() {
        return operations.readPage(
                BarReadOperation.LIST_TABLES,
                // 第十八批 DE 段第 461 条 461-R1：卡座是资料，外审数据时段下照常显示。
                () -> projectReads == null ? repository.listTables(listScope())
                        : projectReads.list(BarReadOperation.LIST_TABLES.permissionCode(), repository::listTables,
                                BarTableRecord::barId, table -> null)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table.manage")
    @Transactional
    public BarTableRecord createTable(BarTableRequest request) {
        return operations.executeWrite(
                "createBarTable",
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableRecord.class,
                BarWriteOperation.CREATE_TABLE,
                () -> tableSessionService.createTable(request)
        );
    }

    public PageResponse<BarTableSpaceBacklogRecord> listTablesWithoutSpace() {
        return operations.readPage(
                BarReadOperation.LIST_TABLES_WITHOUT_SPACE,
                tableSessionService::listTablesWithoutSpace
        );
    }

    // 第十八批 BL 段第 380 条 380-R1（BSM:717）：新建卡座的可选空间清单。
    public PageResponse<BarTableSpaceBinding.Option> listTableSpaceOptions(String barId) {
        return operations.readPage(
                BarReadOperation.LIST_TABLE_SPACE_OPTIONS,
                () -> tableSessionService.listTableSpaceOptions(barId)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table.manage")
    @Transactional
    public BarTableSpaceAssignmentRecord assignTableSpace(String tableId, BarTableSpaceAssignmentRequest request) {
        String id = operations.requireText(tableId, "table_id");
        return operations.executeWrite(
                "assignBarTableSpace:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableSpaceAssignmentRecord.class,
                BarWriteOperation.ASSIGN_TABLE_SPACE,
                () -> tableSessionService.assignTableSpace(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table.open_close")
    @Transactional
    public BarTableRecord openTable(String tableId, OpenBarTableRequest request) {
        String id = operations.requireText(tableId, "table_id");
        return operations.executeWrite(
                "openBarTable:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableRecord.class,
                BarWriteOperation.OPEN_TABLE,
                () -> tableSessionService.openTable(id, request)
        );
    }

    /** 第十批 TK-27-R2：清台登记恢复空闲（BSM L1058），与开台同权限码 bar.table.open_close。 */
    @com.complex.platform.gate.GuardedAction(capability = "bar.table.open_close")
    @Transactional
    public BarTableRecord clearTable(String tableId, BarTableClearRequest request) {
        String id = operations.requireText(tableId, "table_id");
        return operations.executeWrite(
                "clearBarTable:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableRecord.class,
                BarWriteOperation.CLEAR_TABLE,
                () -> tableSessionService.clearTable(id, request)
        );
    }

    /** 第十八批 AA 段第 206 条 206-R1（ENUM:100、BSM:1058「台位停用与恢复由店长及以上操作，填原因留痕」）：商户闸在幂等之前；留痕带原因与前后状态。 */
    @com.complex.platform.gate.GuardedAction(capability = "bar.table.disable")
    @Transactional
    public BarTableRecord disableTable(String tableId, BarTableStatusChangeRequest request) {
        return changeTableStatus(tableId, request, true);
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table.disable")
    @Transactional
    public BarTableRecord enableTable(String tableId, BarTableStatusChangeRequest request) {
        return changeTableStatus(tableId, request, false);
    }

    private BarTableRecord changeTableStatus(String tableId, BarTableStatusChangeRequest request, boolean disable) {
        String id = operations.requireText(tableId, "table_id");
        tableSessionService.requireTableInScope(id);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                (disable ? "disableBarTable:" : "enableBarTable:") + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableRecord.class,
                disable ? BarWriteOperation.DISABLE_TABLE : BarWriteOperation.ENABLE_TABLE,
                detail,
                () -> tableSessionService.changeTableStatus(id, request, disable, detail)
        );
    }

    /**
     * 第十八批 AK 段第 226 条 226-R1（ENUM:100、BSM:1058「异常由系统告警或人工登记进入，处置完成后由当班主管确认恢复，全程留痕。」；第十八批裁决 53）：
     * 人工登记台位异常、当班主管确认恢复；与开台、清台同权限码 bar.table.open_close。商户闸在幂等之前；留痕带原因与前后状态。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.table.open_close")
    @Transactional
    public BarTableRecord markTableAbnormal(String tableId, BarTableStatusChangeRequest request) {
        return changeTableAbnormal(tableId, request, true);
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table.open_close")
    @Transactional
    public BarTableRecord resolveTableAbnormal(String tableId, BarTableStatusChangeRequest request) {
        return changeTableAbnormal(tableId, request, false);
    }

    private BarTableRecord changeTableAbnormal(String tableId, BarTableStatusChangeRequest request, boolean mark) {
        String id = operations.requireText(tableId, "table_id");
        tableSessionService.requireTableInScope(id);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                (mark ? "markBarTableAbnormal:" : "resolveBarTableAbnormal:") + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableRecord.class,
                mark ? BarWriteOperation.MARK_TABLE_ABNORMAL : BarWriteOperation.RESOLVE_TABLE_ABNORMAL,
                detail,
                () -> tableSessionService.changeTableAbnormal(id, request, mark, detail)
        );
    }

    public PageResponse<BarTableSessionRecord> listTableSessions() {
        return operations.readPage(
                BarReadOperation.LIST_TABLE_SESSIONS,
                // 第十八批 DE 段第 461 条 461-R1：外审数据时段按营业日。
                () -> projectReads == null ? repository.listTableSessions(listScope())
                        : projectReads.list(BarReadOperation.LIST_TABLE_SESSIONS.permissionCode(), repository::listTableSessions,
                                BarTableSessionRecord::barId, session -> session.businessDate() == null ? null
                                        : session.businessDate().atStartOfDay(com.complex.platform.common.LocalZone.ID).toInstant())
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table_session.create")
    @Transactional
    public BarTableSessionRecord createTableSession(BarTableSessionRequest request) {
        return operations.executeWrite(
                "createBarTableSession",
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableSessionRecord.class,
                BarWriteOperation.CREATE_TABLE_SESSION,
                () -> {
                    BarTableSessionRecord session = tableSessionService.createTableSession(request);
                    if (!request.hasItems()) {
                        return session;
                    }
                    // 739-R1（BSM:1065）：首单与开台同一事务，首单被拒则会话、占台释放、台位状态一起回滚。
                    BarOrderRecord first = (self == null ? this : self.getObject()).createOrder(new BarOrderRequest(
                            request.idempotencyKey() + ":first-order", request.operatorNote(), request.evidenceAttachmentIds(),
                            request.barId(), request.tableId(), request.reservationId(), request.items(), null, null));
                    return session.withFirstOrderId(first.id());
                }
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table_session.transfer")
    @Transactional
    public BarTableSessionAdjustmentRecord transferTableSession(String sessionId, BarTableTransferRequest request) {
        String id = operations.requireText(sessionId, "session_id");
        return operations.executeWrite(
                "transferBarTableSession:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableSessionAdjustmentRecord.class,
                BarWriteOperation.TRANSFER_TABLE_SESSION,
                () -> tableSessionService.transferTableSession(id, request)
        );
    }

    /**
     * 第十八批 AB 段第 190 条 190-R3（BSM:1079「撤销转台……按转台前快照恢复……并完整留痕」；DEC-R6-19「撤销转台＝按原路回退到转台前的台位与进度并留痕」）：
     * 撤销最近一次转台。HTML 未给撤销另定岗位，撤销是同一转台的原路回退，沿用转台权限；商户闸在幂等之前。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.table_session.transfer")
    @Transactional
    public BarTableSessionAdjustmentRecord undoTableTransfer(String sessionId, BarTableTransferUndoRequest request) {
        String id = operations.requireText(sessionId, "session_id");
        tableSessionService.requireSessionInScope(id);
        return operations.executeWrite(
                "undoBarTableTransfer:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableSessionAdjustmentRecord.class,
                BarWriteOperation.UNDO_TABLE_TRANSFER,
                () -> tableSessionService.undoTableTransfer(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table_session.merge")
    @Transactional
    public BarTableSessionAdjustmentRecord mergeTableSessions(String sessionId, BarTableMergeRequest request) {
        String id = operations.requireText(sessionId, "session_id");
        return operations.executeWrite(
                "mergeBarTableSession:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableSessionAdjustmentRecord.class,
                BarWriteOperation.MERGE_TABLE_SESSIONS,
                () -> tableSessionService.mergeTableSessions(id, request)
        );
    }

    /**
     * 第十八批 K 段 95-R2（BSM 第 1021 行「来源与销售人员的事后改派须店长复核并留痕，只能在该账单结清前办理」；第 1468 行「销售归属改派后，
     * 业绩随提成归属一起改」）：店长持权限本人办理；范围闸在幂等之前；写操作审计留改派前后的来源与销售。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.table_session.create")
    @Transactional
    public BarTableSessionRecord reassignTableSessionAttribution(String sessionId, BarTableSessionAttributionReassignRequest request) {
        String id = operations.requireText(sessionId, "session_id");
        BarTableSessionRecord before = salesAttribution.requireReassignScope(id);
        String source = request.guestSource();
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("guest_source_before", before.guestSource());
        detail.put("sales_staff_id_before", before.salesStaffId() == null ? "" : before.salesStaffId());
        detail.put("guest_source_after", source == null ? "" : source);
        detail.put("sales_staff_id_after", "marketing".equals(source) && request.salesStaffId() != null ? request.salesStaffId().trim() : "");
        return operations.executeWrite("reassignBarTableSessionAttribution:" + id, request.idempotencyKey(), request,
                BarTableSessionRecord.class, BarWriteOperation.REASSIGN_TABLE_SESSION_ATTRIBUTION, detail,
                () -> salesAttribution.reassign(id, source, request.salesStaffId()));
    }

    /** 第十批 TK-27-R3：拆台（BSM L1079「由授权岗位操作」），整笔事务一次性成功或整体失败（DEC-R8-95）。 */
    @com.complex.platform.gate.GuardedAction(capability = "bar.table_session.split")
    @Transactional
    public BarTableSessionAdjustmentRecord splitTableSessions(String sessionId, BarTableSplitRequest request) {
        String id = operations.requireText(sessionId, "session_id");
        return operations.executeWrite(
                "splitBarTableSession:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarTableSessionAdjustmentRecord.class,
                BarWriteOperation.SPLIT_TABLE_SESSIONS,
                () -> tableSessionService.splitTableSessions(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.payment_intent.create")
    @Transactional
    public PaymentIntentRecord createBillPayIntent(String billId, PaymentIntentRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "createBarBillPayIntent:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                PaymentIntentRecord.class,
                BarWriteOperation.CREATE_BILL_PAY_INTENT,
                () -> billingService.createBillPayIntent(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.payment.register")
    public void requestStoredValueCode(String billId, String phone) {
        billingService.requestStoredValueCode(operations.requireText(billId, "bill_id"), phone);
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.payment.register")
    @Transactional
    public BarBillRecord settleBill(String billId, BarBillSettleRequest request) {
        String id = operations.requireText(billId, "bill_id");
        if (locationGuard != null) {
            locationGuard.check("settleBarBill", () -> repository.findBillById(id).map(BarBillRecord::barId)
                    .map(locationGuard::projectOfMerchant).orElse(null));
        }
        return operations.executeWrite(
                "settleBarBill:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillRecord.class,
                BarWriteOperation.SETTLE_BILL,
                () -> billingService.settleBill(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.adjust", admissionAction = "bar.bill_waiver", objectType = "bar_bill")
    @Transactional
    public BarBillAdjustmentRecord applyBillAdjustment(String billId, BarBillAdjustmentRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "adjustBarBill:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillAdjustmentRecord.class,
                BarWriteOperation.APPLY_BILL_ADJUSTMENT,
                () -> billingService.applyBillAdjustment(id, request)
        );
    }

    /**
     * 第十八批 AY 段第 346 条 346-R1（BSM:1064「不足最低消费的要补足」「结账补足的差额按普通消费计入」；BSM:1069「账单调整只用于纠正漏记、多记的数量」）：
     * 补足低消差额（min_spend_top_up）不经账单调整准入复核（bar.bill_waiver），提交即生效；提交编号、写操作与留痕同 {@link #applyBillAdjustment}。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.adjust")
    @Transactional
    public BarBillAdjustmentRecord applyMinSpendTopUp(String billId, BarBillAdjustmentRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "adjustBarBill:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillAdjustmentRecord.class,
                BarWriteOperation.APPLY_BILL_ADJUSTMENT,
                () -> minSpendTopUps == null ? billingService.applyBillAdjustment(id, request) : minSpendTopUps.topUp(id, request)
        );
    }

    /** 第 745 条（BSM:1070）：事故免单走自己的准入动作，由店长、夜班值班经理与娱乐平台公司负责人先后批完才生效。 */
    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.adjust", admissionAction = "bar.bill_accident_waiver", objectType = "bar_bill")
    @Transactional
    public BarBillAdjustmentRecord applyAccidentWaiver(String billId, BarBillAdjustmentRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "adjustBarBill:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillAdjustmentRecord.class,
                BarWriteOperation.APPLY_BILL_ADJUSTMENT,
                () -> billingService.accidentWaivers().apply(id, request)
        );
    }

    /** 过准入闸之前先核一遍，见 {@link BarAccidentWaiverBilling#precheck}。 */
    public void requireAccidentWaivable(String billId, BarBillAdjustmentRequest request) {
        billingService.accidentWaivers().precheck(billId, request);
    }

    public PageResponse<BarBillOperationRecord> listBillOperations(String billId) {
        String id = operations.requireText(billId, "bill_id");
        return operations.readPage(
                BarReadOperation.LIST_BILL_OPERATIONS,
                () -> repository.listBillOperations(id)
        );
    }

    /** 第十一批 TK-04-R5：账单端查看本单商户消费奖励（积分、成长值结果与状态）。 */
    public PageResponse<com.complex.platform.customer.MerchantConsumptionRewardService.RewardView> listBillRewards(String billId) {
        String id = operations.requireText(billId, "bill_id");
        return operations.readPage(BarReadOperation.LIST_BILL_REWARDS, () -> billingService.listBillRewards(id));
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.split_merge")
    @Transactional
    public BarBillOperationRecord splitBill(String billId, BarBillSplitRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "splitBarBill:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillOperationRecord.class,
                BarWriteOperation.SPLIT_BILL,
                () -> billingService.splitBill(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.split_merge")
    @Transactional
    public BarBillOperationRecord mergeBills(String billId, BarBillMergeRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "mergeBarBill:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillOperationRecord.class,
                BarWriteOperation.MERGE_BILLS,
                () -> billingService.mergeBills(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.order_item.void", admissionAction = "bar.order_item_void", objectType = "bar_order_item")
    @Transactional
    public BarOrderItemVoidRecord voidOrderItem(String orderId, BarOrderItemVoidRequest request) {
        String id = operations.requireText(orderId, "order_id");
        return operations.executeWrite(
                "voidBarOrderItem:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderItemVoidRecord.class,
                BarWriteOperation.VOID_ORDER_ITEM,
                () -> orderService.voidOrderItem(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(permission = "bar.order_item.void_decide")
    @Transactional
    public BarOrderItemVoidRecord decideOrderItemVoid(String voidId, BarOrderItemVoidDecisionRequest request) {
        String id = operations.requireText(voidId, "void_id");
        return operations.executeWrite(
                "decideBarOrderItemVoid:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderItemVoidRecord.class,
                BarWriteOperation.DECIDE_ORDER_ITEM_VOID,
                () -> orderService.decideOrderItemVoid(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.reopen", admissionAction = "bar.bill_reopen", objectType = "bar_bill")
    @Transactional
    public BarBillOperationRecord reopenBill(String billId, BarBillReopenRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "reopenBarBill:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillOperationRecord.class,
                BarWriteOperation.REOPEN_BILL,
                () -> billingService.reopenBill(id, request)
        );
    }

    // 第十六批第 16 条（ENUM「异常状态的统一出口」）：字段注入免改构造点（单测未注入＝端点不可用）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarBillAnomalyService anomalyService;

    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.adjust")
    @Transactional
    public BarBillRecord raiseBillAnomaly(String billId, BarBillAnomalyRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "raiseBarBillAnomaly:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillRecord.class,
                BarWriteOperation.RAISE_BILL_ANOMALY,
                Map.of("reason", String.valueOf(request == null ? null : request.reason())),
                () -> anomalyService.raise(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.anomaly.resolve")
    @Transactional
    public BarBillRecord resolveBillAnomaly(String billId, BarBillAnomalyResolveRequest request) {
        String id = operations.requireText(billId, "bill_id");
        // 第十八批 AK 段第 225 条 225-R1：范围闸在幂等之前（BarBillAnomalyService.requireResolveScope）。
        anomalyService.requireResolveScope(id);
        return operations.executeWrite(
                "resolveBarBillAnomaly:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillRecord.class,
                BarWriteOperation.RESOLVE_BILL_ANOMALY,
                Map.of("resolution", String.valueOf(request == null ? null : request.resolution()),
                        "reason", String.valueOf(request == null ? null : request.reason())),
                () -> anomalyService.resolve(id, request)
        );
    }

    // 第十八批 T 段第 157 条 157-R2：字段注入免改构造点（单测未注入＝挂起端点不可用、订单列表不带挂起状态）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarOrderSuspensionService suspensions;

    // 第十八批 AY 段第 342 条 342-R1：已结账单所在开台会话仍有低消差额时，补足另开补足账单（字段注入免改构造点；单测未注入即照旧走账单调整）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarMinSpendTopUpBillService minSpendTopUps;

    // 157-R5：转坏账鉴权含关台未付清待办升级后的店长与夜班值班经理（字段注入免改构造点）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarUnpaidCloseTodoService unpaidCloseTodos;

    /** 第十八批 T 段第 157 条 157-R2：收银员挂起包厢未付款订单；商户闸在幂等之前；成功留痕带账单号、金额、桌台、责任人、原因与班次。 */
    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.hang")
    @Transactional
    public BarOrderSuspensionService.Suspension suspendOrder(String orderId, BarOrderSuspensionService.SuspendRequest request) {
        String id = operations.requireText(orderId, "order_id");
        suspensions.requireOrderScope(id);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                "suspendBarOrder:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderSuspensionService.Suspension.class,
                BarWriteOperation.SUSPEND_ORDER,
                detail,
                () -> suspensions.suspend(id, request, detail)
        );
    }

    /**
     * 第十八批 T 段第 157 条 157-R3（BSM:1109「经理确认最终无法收款后转为坏账损耗处理中并解除该订单对交班、日结的阻断」）：经理确认挂起订单无法收款；
     * 商户闸在幂等之前；成功留痕带原因、未收售价、库存成本与赔偿汇总。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.hang_cancel")
    @Transactional
    public BarOrderSuspensionService.Suspension confirmSuspensionBadDebt(String orderId, BarOrderSuspensionService.BadDebtRequest request) {
        String id = operations.requireText(orderId, "order_id");
        unpaidCloseTodos.requireBadDebtAuthority(id);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                "confirmBarOrderBadDebt:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderSuspensionService.Suspension.class,
                BarWriteOperation.CONFIRM_SUSPENSION_BAD_DEBT,
                detail,
                () -> suspensions.confirmBadDebt(id, request, detail)
        );
    }

    /**
     * 第十八批 T 段第 157 条 157-R3（BSM:1111「财务确认未收售价、库存成本和赔偿记录均完成后，订单转为已核销结案」）：财务核销结案；
     * 综合体范围闸在幂等之前；成功留痕带未收售价、库存成本与赔偿汇总。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.ar_ap.manage")
    @Transactional
    public BarOrderSuspensionService.Suspension writeOffSuspension(String orderId, BarOrderSuspensionService.WriteOffRequest request) {
        String id = operations.requireText(orderId, "order_id");
        suspensions.requireWriteOffScope(id);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                "writeOffBarOrderSuspension:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderSuspensionService.Suspension.class,
                BarWriteOperation.WRITE_OFF_SUSPENSION,
                detail,
                () -> suspensions.writeOff(id, request, detail)
        );
    }

    /**
     * 第十八批 T 段第 157 条 157-R6（BSM:1107「已出品挂起订单取消须经理审批。能回库的商品继续执行既有退菜、退酒和高价值退品证据审批链」）：收银员对已挂起待付款的
     * 包厢订单勾选可回库的已出品明细发起取消；商户闸在幂等之前；成功留痕带所列明细、原因与原因码。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.hang")
    @Transactional
    public BarOrderSuspensionService.Suspension requestSuspensionCancel(String orderId, BarOrderSuspensionService.CancelRequest request) {
        String id = operations.requireText(orderId, "order_id");
        suspensions.requireOrderScope(id);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                "requestBarOrderSuspensionCancel:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderSuspensionService.Suspension.class,
                BarWriteOperation.REQUEST_SUSPENSION_CANCEL,
                detail,
                () -> suspensions.requestCancel(id, request, detail)
        );
    }

    /**
     * 157-R6（PGM:699「经理审批取消」；BSM:1108「取消审批生效与付款成功只能有一项先完成，先完成者生效」）：经理批准或驳回挂起订单取消；商户闸在幂等之前；
     * 成功留痕带审批结论与意见。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.hang_cancel")
    @Transactional
    public BarOrderSuspensionService.Suspension decideSuspensionCancel(String orderId,
            BarOrderSuspensionService.CancelDecisionRequest request) {
        String id = operations.requireText(orderId, "order_id");
        suspensions.requireOrderScope(id);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                "decideBarOrderSuspensionCancel:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarOrderSuspensionService.Suspension.class,
                BarWriteOperation.DECIDE_SUSPENSION_CANCEL,
                detail,
                () -> suspensions.decideCancel(id, request, detail)
        );
    }

    /**
     * 第十八批 AK 段第 221 条 221-R1（BSM:1069「沽清（卖完、临时下架）均需主管审批留痕」；ENUM:111「沽清分两档：临时沽清（本营业日有效，
     * 营业日切换时点自动恢复在售）与长期下架（须主管审批解除后才恢复）；沽清与解除同样须审批留痕」）：临时沽清、长期下架、解除沽清各是一种
     * 主管复核动作（V625 三条恒阻断策略）——首次提交建复核单，主管批准后原样再提交才生效，批准只放行所批的那一种。
     */
    @com.complex.platform.gate.GuardedAction(capability = "bar.product.sold_out", admissionAction = "bar.product_sold_out", objectType = "bar_product")
    @Transactional
    public BarProductRecord markProductSoldOutTemporary(String productId, BarProductSoldOutRequest request) {
        return changeProductSoldOut(productId, request, BarWriteOperation.MARK_PRODUCT_SOLD_OUT, "temporary");
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.product.sold_out", admissionAction = "bar.product_delist", objectType = "bar_product")
    @Transactional
    public BarProductRecord delistProduct(String productId, BarProductSoldOutRequest request) {
        return changeProductSoldOut(productId, request, BarWriteOperation.DELIST_PRODUCT, "long_term");
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.product.sold_out", admissionAction = "bar.product_sold_out_release", objectType = "bar_product")
    @Transactional
    public BarProductRecord releaseProductSoldOut(String productId, BarProductSoldOutRequest request) {
        return changeProductSoldOut(productId, request, BarWriteOperation.RELEASE_PRODUCT_SOLD_OUT, null);
    }

    /** soldOutType＝目标档位（temporary、long_term），空＝解除沽清。成功留痕明细（档位、到期时间、原因）由业务动作执行时填入。 */
    private BarProductRecord changeProductSoldOut(String productId, BarProductSoldOutRequest request, BarWriteOperation operation,
            String soldOutType) {
        String id = operations.requireText(productId, "product_id");
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                "markBarProductSoldOut:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarProductRecord.class,
                operation,
                detail,
                () -> orderService.markSoldOut(id, request, soldOutType, detail)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.bill.tip")
    @Transactional
    public BarBillRecord addBillTip(String billId, BarBillTipRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "addBarBillTip:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarBillRecord.class,
                BarWriteOperation.ADD_BILL_TIP,
                () -> billingService.addTip(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.table_commission.calculate")
    @Transactional
    public BarCommissionCalculationRecord calculateCommission(String billId, CommissionCalculateRequest request) {
        String id = operations.requireText(billId, "bill_id");
        return operations.executeWrite(
                "calculateBarTableCommission:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarCommissionCalculationRecord.class,
                BarWriteOperation.CALCULATE_COMMISSION,
                () -> billingService.calculateCommission(id, request)
        );
    }

    // ── V095 交班 / 班结对账 ──────────────────────────────────────────────────
    public PageResponse<BarShiftRecord> listShifts() {
        return operations.readPage(
                BarReadOperation.LIST_SHIFTS,
                () -> {
                    // 第十八批 R 段第 142 条 142-R3：只持日结管理码、不持交班管理码的项目侧账号按该码可触及的项目列各酒吧班次；
                    // 商户账号、平台管理员与持交班管理码的读法不改。
                    var actor = authorizationService.currentActor();
                    if (!authorizationService.isPlatformAdmin(actor)
                            && authorizationService.currentMerchantIdQuietly().isEmpty()
                            && !authorizationService.currentActorHasPermission("bar.shift.manage")) {
                        return withStaffNames(repository.listShiftsInProjects(authorizationService
                                .projectReach(actor, BarShiftService.FINANCE_REVIEW).organizationIds()));
                    }
                    // 第十八批 AY 段第 344 条 344-R1（第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；BSM:576）：最高权限持全部权限码、走这一行，看全部酒吧班次。
                    return withStaffNames(repository.listShifts(listScope()));
                }
        );
    }

    private List<BarShiftRecord> withStaffNames(List<BarShiftRecord> shifts) {
        if (displayNames == null) {
            return shifts;
        }
        java.util.Set<String> userIds = new java.util.HashSet<>();
        shifts.forEach(shift -> {
            userIds.add(shift.cashierUserId());
            shift.members().forEach(member -> userIds.add(member.userId()));
        });
        Map<String, String> names = displayNames.staffNames(userIds);
        return shifts.stream().map(shift -> shift.withNames(names)).toList();
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.shift.manage")
    @Transactional
    public BarShiftRecord openShift(BarShiftOpenRequest request) {
        return operations.executeWrite(
                "openBarShift",
                request == null ? null : request.idempotencyKey(),
                request,
                BarShiftRecord.class,
                BarWriteOperation.OPEN_SHIFT,
                () -> shiftService.openShift(request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "bar.shift.close", admissionAction = "bar.shift_close", objectType = "bar_shift")
    @Transactional
    public BarShiftRecord closeShift(String shiftId, BarShiftCloseRequest request) {
        String id = operations.requireText(shiftId, "shift_id");
        return operations.executeWrite(
                "closeBarShift:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarShiftRecord.class,
                BarWriteOperation.CLOSE_SHIFT,
                () -> shiftService.closeShift(id, request)
        );
    }

    /** 第十八批 R 段第 142 条 142-R4：加入同一钱箱；商户闸在幂等之前（BarShiftService.requireShiftBar）。 */
    @com.complex.platform.gate.GuardedAction(capability = "bar.shift.manage")
    @Transactional
    public BarShiftRecord joinShift(String shiftId, BarShiftActionRequest request) {
        String id = operations.requireText(shiftId, "shift_id");
        shiftService.requireShiftBar(id);
        return operations.executeWrite(
                "joinBarShift:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarShiftRecord.class,
                BarWriteOperation.JOIN_SHIFT,
                () -> shiftService.joinShift(id, request)
        );
    }

    /** 第十八批 R 段第 142 条 142-R1：财务复核平账；范围闸、本人闸（第 639 条）依次在幂等之前；短款补款明细进成功留痕（第 640 条）。 */
    @com.complex.platform.gate.GuardedAction(capability = "finance.daily_close.manage")
    @Transactional
    public BarShiftRecord resolveShift(String shiftId, BarShiftResolveRequest request) {
        String id = operations.requireText(shiftId, "shift_id");
        shiftService.requireFinanceScope(id);
        shiftService.requireNotOwnShift(id, false);
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        return operations.executeWriteFilling(
                "resolveBarShift:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarShiftRecord.class,
                BarWriteOperation.RESOLVE_SHIFT,
                detail,
                () -> shiftService.resolveShift(id, request, detail)
        );
    }

    /** 第十八批 R 段第 142 条 142-R2：交班单签字；身份闸在幂等之前（BarShiftService.requireSigner）。 */
    @com.complex.platform.gate.GuardedAction(capability = "bar.shift.manage")
    @Transactional
    public BarShiftRecord signShift(String shiftId, BarShiftActionRequest request) {
        String id = operations.requireText(shiftId, "shift_id");
        shiftService.requireSigner(id);
        return operations.executeWrite(
                "signBarShift:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarShiftRecord.class,
                BarWriteOperation.SIGN_SHIFT,
                () -> shiftService.signShift(id, request)
        );
    }

    /** 第十八批 R 段第 142 条 142-R2：财务见证归档；范围闸同复核平账，本人闸（第 639 条）含接班人，都在幂等之前。 */
    @com.complex.platform.gate.GuardedAction(capability = "finance.daily_close.manage")
    @Transactional
    public BarShiftRecord witnessShift(String shiftId, BarShiftActionRequest request) {
        String id = operations.requireText(shiftId, "shift_id");
        shiftService.requireFinanceScope(id);
        shiftService.requireNotOwnShift(id, true);
        return operations.executeWrite(
                "witnessBarShift:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                BarShiftRecord.class,
                BarWriteOperation.WITNESS_SHIFT,
                () -> shiftService.witnessShift(id, request)
        );
    }
}
