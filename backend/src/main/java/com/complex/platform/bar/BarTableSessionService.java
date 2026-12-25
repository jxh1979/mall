package com.complex.platform.bar;

// 文件版本：V0.17

import static com.complex.platform.bar.BarValidation.*;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class BarTableSessionService {

    private static final String CURRENCY_CNY = "CNY";

    @org.springframework.beans.factory.annotation.Autowired
    BarServiceResponsibilityService serviceResponsibilities;
    // 第十批 TK-24-R3：并台/转台后按新台组进度判定金达标退回（字段注入免改构造点；单测手工置位）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarDepositSettlementService depositSettlements;
    // 第十批 TK-27-R3：拆台时人工订单归属留痕（字段注入同上；单测手工置位）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    AuditEventService auditEvents;
    // 第十八批第 1 条（ENUM:187「以开台或下单时点所属的营业日为准」）：开台营业日按该酒吧营业日由服务端确定。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.common.BusinessDayResolver businessDays = new com.complex.platform.common.BusinessDayResolver();
    // 第十八批 AB 段第 190 条 190-R2：转台次数达上限须主管审批（字段注入同上；单测不置位即不设闸）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarTransferLimitApprovalService transferLimitApprovals;
    // 第十八批 BL 段第 380 条 380-R1：建台位必带所属空间（字段注入同上；手工装配的单测不置位即不核、不写空间）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarTableSpaceBinding spaceBinding;
    // 第 886 条 R4（BSM:1437）：带订台的卡座与 VIP 包座开台后赠订台人一张停车抵免券（字段注入免改构造点；停车场依赖面大，延迟解析）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    com.complex.platform.parking.ParkingVoucherService parkingVouchers;
    // 第 1216 条（规矩 120）：没订台的开台按客人手机号看当天已核销的门票从哪买的（字段注入同上；单测不置位即不查票）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.customer.MerchantConsumptionRewardService merchantRewards;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.ticketing.TicketEntryChannelLookup entryChannels;

    private final BarRepository repository;
    private final AuthorizationService authorizationService;

    public BarTableSessionService(BarRepository repository, AuthorizationService authorizationService) {
        this.repository = repository;
        this.authorizationService = authorizationService;
    }

    BarTableRecord createTable(BarTableRequest request) {
        BarTableRequest actual = requireRequest(request);
        String merchantId = tableOwner(actual.barId());
        // 第十八批 BL 段第 380 条 380-R1（BSM:717）：所属空间须为该酒吧名下启用中的空间，与台位同一事务写入（BarService.createTable 已是事务）。
        String spaceId = spaceBinding == null ? null : spaceBinding.requireOwned(merchantId, actual.spaceId());
        Instant now = Instant.now();
        String slug = slug(actual.idempotencyKey());
        // 第十八批 Q 段 151-R2：只录可进人数一个数，免通票入场名额就是它（BSM:1036「已确认与已入场总人数不超过卡座可进人数。」；
        // ENUM:105「成员确认接受即占用该卡座的免通票入场名额」），allowed_pass_free_guest_count 列写同一个数。
        int capacity = nonNegative(actual.capacity(), "capacity");
        long minimumSpend = nonNegative(actual.minimumSpendCent(), "minimum_spend_cent");
        BarTableRecord saved = repository.saveTable(new BarTableRecord(
                "table_" + slug,
                requireText(actual.barId(), "bar_id"),
                merchantId,
                "T-" + slug.toUpperCase(Locale.ROOT),
                requireText(actual.tableName(), "table_name"),
                trimToDefault(actual.tableType(), "card_seat"),
                capacity,
                capacity,
                minimumSpend,
                CURRENCY_CNY,
                trimToDefault(actual.status(), "active"),
                now,
                now
        ));
        if (spaceId != null) {
            repository.assignTableSpace(saved.id(), spaceId);
        }
        return saved;
    }

    /**
     * 第十八批 BL 段第 389 条 389-R1（BSM:1017「桌台、商品、分类、套餐等都归属到具体的酒吧商户」；BSM:717）：台位所属商户——
     * 挂商户的账号取本人商户，平台管理员取所选酒吧（酒吧即商户，V267）。
     */
    String tableOwner(String barId) {
        return authorizationService.currentMerchantScope().orElseGet(() -> requireText(barId, "bar_id"));
    }

    /** 第十八批 BL 段第 380 条 380-R1：该酒吧可选空间清单（挂商户的账号按本人商户取，不看 bar_id）。 */
    List<BarTableSpaceBinding.Option> listTableSpaceOptions(String barId) {
        return spaceBinding.options(tableOwner(barId));
    }

    BarTableRecord openTable(String tableId, OpenBarTableRequest request) {
        OpenBarTableRequest actual = requireRequest(request);
        BarTableRecord table = repository.findTableById(tableId)
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "台位不存在或已被删除"));
        checkMerchantOwnership(table.merchantId());
        if (!"active".equals(table.status())) {
            throw ApiException.conflict("BAR_TABLE_NOT_OPENABLE", "该台位未启用");
        }
        // 第十八批 EI 段 739-R3（BSM:1065「未达到的不允许开台或提交首单」）：本接口不收商品，有最低消费的台位只能走开台会话。
        if (table.minConsumptionCent() > 0) {
            throw ApiException.conflict("BAR_MIN_CONSUMPTION_NOT_MET", "该台位有最低消费，请走开台并选好首单");
        }
        String reservationId = requireText(actual.reservationId(), "reservation_id");
        BarReservationRecord reservation = repository.findReservationById(reservationId)
                .orElseThrow(() -> ApiException.notFound("BAR_RESERVATION_NOT_FOUND", "订台记录不存在或已被删除"));
        if (!table.id().equals(reservation.tableId())) {
            throw ApiException.conflict("BAR_TABLE_RESERVATION_MISMATCH", "该订台不是本台位的预订");
        }
        requireNotHeldByOther(table.id(), reservation.id());
        // ROOT-03-R19（ENUM 第 100 行「已预留只能经取消订台、超时释放、到店开台三条路径退出」）：到店开台即退出占台。
        repository.releaseHold(reservation.id());
        return repository.saveTable(tableWithStatus(table, "opened", Instant.now()));
    }

    /**
     * 第十批 TK-27-R2：清台登记恢复空闲（BSM L1058「关台成功后台位自动进入待清台；由负责该台位的服务员完成清理后在系统登记
     * 恢复空闲，散台与卡座同一动作」）。只接受待清台台位；关台已保证待清台台位没有开台中的会话。
     */
    BarTableRecord clearTable(String tableId, BarTableClearRequest request) {
        requireRequest(request);
        BarTableRecord table = repository.findTableById(tableId)
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "台位不存在或已被删除"));
        checkMerchantOwnership(table.merchantId());
        if (!"pending_clear".equals(table.status())) {
            throw ApiException.conflict("BAR_TABLE_NOT_PENDING_CLEAR", "台位不在待清台状态，不能登记恢复空闲");
        }
        return repository.saveTable(tableWithStatus(table, "active", Instant.now()));
    }

    /** 第十八批 AA 段第 206 条 206-R1：停用、恢复的商户闸（BarService 在幂等之前调用）。 */
    BarTableRecord requireTableInScope(String tableId) {
        BarTableRecord table = repository.findTableById(tableId)
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "台位不存在或已被删除"));
        checkMerchantOwnership(table.merchantId());
        return table;
    }

    /**
     * 第十八批 AA 段第 206 条 206-R1（ENUM:100「已预留只能经取消订台、超时释放、到店开台三条路径退出」「台位停用与恢复由店长及以上操作，填原因留痕」）：
     * 停用只收空闲台位（active 且没有被有效预留占着），恢复只收停用台位；先锁台位行，与订台占台（holdTable）串行。开台、转入、订台本就只认 active。
     */
    BarTableRecord changeTableStatus(String tableId, BarTableStatusChangeRequest request, boolean disable, Map<String, Object> detail) {
        String reason = requireText(requireRequest(request).reason(), "reason");
        repository.lockTable(tableId);
        BarTableRecord table = requireTableInScope(tableId);
        if (disable && (!"active".equals(table.status()) || repository.findHeldReservationId(tableId).isPresent())) {
            throw ApiException.conflict("BAR_TABLE_NOT_DISABLABLE", "只有空闲台位可以停用；已预留、已开台、待清台的须先按取消订台、关台、清台流程回到空闲");
        }
        if (!disable && !"disabled".equals(table.status())) {
            throw ApiException.conflict("BAR_TABLE_NOT_DISABLED", "该台位未停用，不能恢复");
        }
        String after = disable ? "disabled" : "active";
        detail.put("reason", reason);
        detail.put("status_before", table.status());
        detail.put("status_after", after);
        return repository.saveTable(tableWithStatus(table, after, Instant.now()));
    }

    /**
     * 第十八批 AK 段第 226 条 226-R1（ENUM:100、BSM:1058「异常由系统告警或人工登记进入，处置完成后由当班主管确认恢复，全程留痕。」「已预留只能经
     * 取消订台、超时释放、到店开台三条路径退出」；第十八批裁决 53）：登记只收空闲（active 且没有被有效预留占着）或待清台的台位；确认恢复只收异常台位、
     * 回空闲，确认人须为当班主管（第十批裁决 6：本酒吧账号、此刻有排班；开关台权限由入口把关）。先锁台位行，与订台占台（holdTable）串行。
     * 开台、转入、订台本就只认 active，异常台位自然不可用。
     */
    BarTableRecord changeTableAbnormal(String tableId, BarTableStatusChangeRequest request, boolean mark, Map<String, Object> detail) {
        String reason = requireText(requireRequest(request).reason(), "reason");
        repository.lockTable(tableId);
        BarTableRecord table = requireTableInScope(tableId);
        if (mark) {
            boolean idle = "active".equals(table.status()) && repository.findHeldReservationId(tableId).isEmpty();
            if (!idle && !"pending_clear".equals(table.status())) {
                throw ApiException.conflict("BAR_TABLE_NOT_ABNORMALIZABLE",
                        "只有空闲或待清台的台位可以登记异常；已预留的须先取消订台，已开台的请先转台或关台后再登记");
            }
        } else {
            if (!"abnormal".equals(table.status())) {
                throw ApiException.conflict("BAR_TABLE_NOT_ABNORMAL", "该台位不在异常状态，不能确认恢复");
            }
            if (!repository.isStaffOnDutyAtBar(authorizationService.currentActor().id(), table.barId(), Instant.now())) {
                throw ApiException.forbidden("BAR_TABLE_RESOLVER_NOT_ON_DUTY", "只有当班主管可以确认恢复");
            }
        }
        String after = mark ? "abnormal" : "active";
        detail.put("reason", reason);
        detail.put("status_before", table.status());
        detail.put("status_after", after);
        return repository.saveTable(tableWithStatus(table, after, Instant.now()));
    }

    // 平台直营会话的租户占位：bar_table_sessions.merchant_id 为 NOT NULL（V019），
    // 而平台管理员/平台直营桌台的 merchant_id 为空，用与 analytics 同口径的 __platform__ 占位，
    // 既满足非空约束又不落进任何商户的行级隔离查询（WHERE merchant_id = :scope 永不命中占位）。
    private static final String PLATFORM_MERCHANT_PLACEHOLDER = "__platform__";

    BarTableSessionRecord createTableSession(BarTableSessionRequest request) {
        BarTableSessionRequest actual = requireRequest(request);
        BarTableRecord table = repository.findTableById(requireText(actual.tableId(), "table_id"))
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "台位不存在或已被删除"));
        // 会话商户归属：优先调用方商户范围，其次桌台商户，平台直营（皆空）落 __platform__ 占位满足非空约束。
        String merchantId = authorizationService.currentMerchantScope()
                .or(() -> Optional.ofNullable(trimToNull(table.merchantId())))
                .orElse(PLATFORM_MERCHANT_PLACEHOLDER);
        String barId = requireText(actual.barId(), "bar_id");
        if (!barId.equals(table.barId())) {
            throw ApiException.conflict("BAR_SCOPE_MISMATCH", "开台必须在台位所在的酒吧进行");
        }
        if (!"active".equals(table.status()) && !"opened".equals(table.status())) {
            throw ApiException.conflict("BAR_TABLE_NOT_OPENABLE", "该台位当前不可开台");
        }
        // 第十八批 EI 段 739-R1（BSM:1065「有最低消费的台位，所选可计入最低消费的商品金额达到该台位适用的最低消费，才能确认开台并提交首单」）：
        // 没带首单先拦，此时占台还没放；带了的由 BarService 在同一事务里成单判金额，不达标整笔回滚。
        if (table.minConsumptionCent() > 0 && !actual.hasItems()) {
            throw ApiException.conflict("BAR_MIN_CONSUMPTION_NOT_MET", "该台位有最低消费，须同时选好达到最低消费的首单商品才能开台");
        }
        Instant now = Instant.now();
        // 第十八批 I 段 86-R3（BSM 第 1077 行「主责服务提供人按当日该场次排班指派到该卡座，同一卡座在不同场次可以更换」；DEC-R4-2026-08-04-25）：
        // 卡座与 VIP 包坐的主责服务人须为该卡座点位此刻已发布排班或真实顶班人员；不填时当班恰好一人即指派该人，多人或无人留空
        // （由开台人在当班人员里指定，或之后经服务交接、服务责任补录补上）。散台、吧台位照旧取请求值。
        String serviceStaffId = trimToNull(actual.serviceStaffId());
        if (serviceResponsibilities != null && java.util.Set.of("card_seat", "vip").contains(table.tableType())) {
            List<String> scheduled = serviceResponsibilities.scheduledServiceStaff(table.id(), now);
            if (serviceStaffId == null) {
                serviceStaffId = scheduled.size() == 1 ? scheduled.getFirst() : null;
            } else if (!scheduled.contains(serviceStaffId)) {
                throw ApiException.conflict("BAR_SERVICE_STAFF_NOT_SCHEDULED", "主责服务人须为该卡座点位当日该场次已发布排班或真实顶班人员");
            }
        }
        BarReservationRecord reservation = null;
        String reservationId = trimToNull(actual.reservationId());
        String guestPhone = reservationId == null ? guestPhone(actual) : null;
        requireNotHeldByOther(table.id(), reservationId);
        if (reservationId != null) {
            reservation = repository.findReservationById(reservationId)
                    .orElseThrow(() -> ApiException.notFound("BAR_RESERVATION_NOT_FOUND", "订台记录不存在或已被删除"));
            if (!barId.equals(reservation.barId()) || !table.id().equals(reservation.tableId())) {
                throw ApiException.conflict("BAR_SCOPE_MISMATCH", "该订台不属于此台位会话");
            }
            // ROOT-03-R19：到店开台即退出占台（ENUM 第 100 行三条退出路径之一）。
            repository.releaseHold(reservation.id());
        }
        repository.saveTable(tableWithStatus(table, "opened", now));
        LocalDate businessDate = businessDays.businessDate(null, barId, now);
        String ticketSource = guestPhone == null ? null : ticketSource(guestPhone, table, businessDate, actual.idempotencyKey());
        // 第十八批 I 段 86-R2（BSM 第 1021 行「由有销售归属的订台开台的，自动记营销带客并带出该销售人员；……直接到店开台默认记自来客——此时现场可
        // 人工补选营销带客并选定销售人员」）：带订台一律取该订台的销售（员工代订＝经手员工，客人自助订台为空），请求销售只在直接到店时作现场补选。
        String sales = reservation != null ? reservation.salesStaffId() : ticketSource != null ? null : trimToNull(actual.salesStaffId());
        // 第十八批 K 段 95-R1（BSM 第 1021 行「经平台自有渠道订台或购票到店的，自动记平台自有渠道」；规矩 120「有订台的先看订台，没订台才看门票」）：
        // 带订台且不是员工代订（客人在 App／小程序自助订台）记平台自有渠道；没订台的先看门票；否则有销售记营销带客；否则自来客。
        // 来源与销售成对（营销带客⇔有销售），提成判定（账单无销售不计提成）即引用此记录。
        String guestSource = ticketSource != null ? ticketSource
                : reservation != null && !"staff".equals(reservation.orderSource()) ? "platform_own"
                : sales != null ? "marketing" : "walk_in";
        BarTableSessionRecord created = repository.saveTableSession(new BarTableSessionRecord(
                "session_" + slug(actual.idempotencyKey()),
                barId,
                merchantId,
                businessDate,
                table.id(),
                reservationId,
                trimToDefault(actual.customerId(), reservation == null ? null : reservation.customerId()),
                nonNegative(actual.guestCount(), "guest_count"),
                table.minConsumptionCent(),
                table.allowedPassFreeGuestCount(),
                sales,
                serviceStaffId,
                guestSource,
                "open",
                now,
                null,
                null,
                1L,
                now,
                now
        ));
        if (serviceResponsibilities != null) serviceResponsibilities.recordOpened(created);
        if (parkingVouchers != null && reservation != null) parkingVouchers.giftReservationHolder(reservation.id());
        return created;
    }

    /** 没订台时报的客人手机号；没报为空。没看过门票就不知道命没命中，不能先补选销售（BSM:1021「以上都不命中的……此时现场可人工补选营销带客」）。 */
    private static String guestPhone(BarTableSessionRequest request) {
        String phone = trimToNull(request.customerPhone());
        if (phone == null) {
            if (trimToNull(request.salesStaffId()) != null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "补选销售前须填客人手机号，先按当天已核销的门票判客人来源");
            }
            return null;
        }
        phone = phone.replaceAll("[\\s-]", "");
        if (!phone.matches("1\\d{10}")) {
            throw ApiException.badRequest("VALIDATION_FAILED", "客人手机号须为 11 位手机号");
        }
        return phone;
    }

    /** 第 1216 条（规矩 120；BSM:780「当天」按营业日）：客人本营业日已核销的门票定下的来源；没有这样的票为空，照直接到店。查客人留痕（PGM:878）。 */
    private String ticketSource(String phone, BarTableRecord table, LocalDate businessDate, String idempotencyKey) {
        if (merchantRewards == null || entryChannels == null) {
            return null;
        }
        String customerId = merchantRewards.lookupByPhone("bar_table_session_source", table.id(), phone, "bar.table_session.create", idempotencyKey)
                .map(com.complex.platform.customer.CustomerRecord::id).orElse(null);
        String channel = entryChannels.latestSince(customerId, phone, businessDays.start(null, table.barId(), businessDate)).orElse("");
        if (com.complex.platform.ticketing.TicketOrderService.THIRD_PARTY_SALES_CHANNELS.contains(channel)) {
            return "channel_reflow";
        }
        // 门口一体机、后台由工作人员代卖的（kiosk、admin）照直接到店，可现场补选营销带客。
        return java.util.Set.of("app", "miniapp").contains(channel) ? "platform_own" : null;
    }

    BarTableSpaceAssignmentRecord assignTableSpace(String tableId, BarTableSpaceAssignmentRequest request) {
        BarTableSpaceAssignmentRequest actual = requireRequest(request);
        String id = requireText(tableId, "table_id");
        String spaceId = requireText(actual.spaceId(), "space_id");
        BarTableRecord table = repository.findTableById(id)
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "台位不存在或已被删除"));
        checkMerchantOwnership(table.merchantId());
        // 空间必须存在；且若属于某商户，必须与桌台同商户（不可指派到他商户空间，currentMerchantScope 隔离）。
        String spaceMerchant = repository.findSpaceMerchant(spaceId)
                .orElseThrow(() -> ApiException.notFound("SPACE_NOT_FOUND", "铺位不存在或已被删除"));
        if (!spaceMerchant.isBlank() && table.merchantId() != null && !spaceMerchant.equals(table.merchantId())) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "该铺位属于其他商户");
        }
        // 再以调用方商户范围兜底校验（防止桌台 merchant_id 为空时被越权指派他商户空间）。
        Optional<String> scope = authorizationService.currentMerchantScope();
        if (scope.isPresent() && !spaceMerchant.isBlank() && !scope.get().equals(spaceMerchant)) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "该铺位属于其他商户");
        }
        if (repository.assignTableSpace(id, spaceId) == 0) {
            throw ApiException.notFound("BAR_TABLE_NOT_FOUND", "台位不存在或已被删除");
        }
        return new BarTableSpaceAssignmentRecord(id, spaceId, Instant.now());
    }

    java.util.List<BarTableSpaceBacklogRecord> listTablesWithoutSpace() {
        return repository.listTablesWithoutSpace(authorizationService.currentMerchantReadScope());
    }

    BarTableSessionAdjustmentRecord transferTableSession(String sessionId, BarTableTransferRequest request) {
        BarTableTransferRequest actual = requireRequest(request);
        BarTableSessionRecord session = requireOpenTableSession(sessionId);
        checkMerchantOwnership(session.merchantId());
        requireSessionVersion(session, actual.sessionVersion());
        String requestedBy = authorizationService.currentActor().id();
        BarTableRecord sourceTable = repository.findTableById(session.tableId())
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "转出台位不存在或已被删除"));
        BarTableRecord targetTable = repository.findTableById(requireText(actual.targetTableId(), "target_table_id"))
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "转入台位不存在或已被删除"));
        if (!session.barId().equals(targetTable.barId())) {
            throw ApiException.conflict("BAR_SCOPE_MISMATCH", "转台不能跨酒吧");
        }
        if (!"active".equals(targetTable.status())) {
            throw ApiException.conflict("BAR_TABLE_NOT_TRANSFERABLE", "转入台位未启用");
        }
        requireNotHeldByOther(targetTable.id(), null);
        // 第十八批 S 段第 167 条 167-R1（BSM:1079「按目标台可邀请人数校验“已接受但尚未入场成员数＋已入场成员数”。超额即阻断转台，
        // 只能由开卡人先明确移出足够的未入场成员」「单台转台与合并台组转台同样适用」；ENUM:114 同句）：先锁台组根会话行，
        // 台组（含整体转台前旧链）各订台的成员合计超过目标台可邀请人数即 409，整笔不转。
        repository.lockTableSession(session.id());
        int inviteOccupied = BarInvitationQuota.members(repository, session.id()).size();
        int inviteAfter = targetTable.allowedPassFreeGuestCount();
        if (inviteOccupied > inviteAfter) {
            throw ApiException.conflict("BAR_TRANSFER_INVITATION_OVER_CAPACITY", "已接受未入场与已入场共 " + inviteOccupied
                    + " 人，超过目标台可邀请人数 " + inviteAfter + " 人，须由开卡人先在 App/小程序移出未入场的被邀请人后再转台");
        }
        int inviteBefore = BarInvitationQuota.capacity(repository, session.id());
        // 第十批 TK-24-R2（BSM L1079「合并台组整体转台到目标台后……原台及原并台关系不再参加之后的……数值计算」
        // 「原台已经发生的消费金额随台结转」；DEC-R8-95）：转台前记下当前并台链与合计阈值；转台后旧链子会话改
        // merged_transferred（只保留消费与留款、不再参与阈值、并台与拆台），目标台成为新的独立起点。
        long thresholdBefore = BarMinSpend.thresholdCent(repository, session.id());
        List<String> oldChain = repository.familySessionIds(session.id(), false).stream()
                .filter(id -> !id.equals(session.id())).toList();
        Instant now = Instant.now();
        String targetStaff = requireText(actual.targetServiceStaffId(), "target_service_staff_id");
        if (serviceResponsibilities != null) serviceResponsibilities.requireTransferStaff(targetTable.id(), targetStaff, now);
        // 第十八批 AB 段第 190 条 190-R2（BSM:1079「同一会话的转台次数不得超过后台配置的上限……达到上限后须主管审批才能继续转台」；
        // DEC-R6-19「达上限须主管审批」）：已转次数＝本会话转台留痕条数（撤销不减），达到本酒吧上限（未配置 10 次）时，有同目标台已批准未用的
        // 超限转台申请即用掉继续；有待审批的 409；都没有就提交申请（独立事务）后 409，提示带审批单号。闸在任何写入之前。
        int transferCount = (int) repository.listTableSessionAdjustments(session.id()).stream()
                .filter(adjustment -> "transfer".equals(adjustment.adjustmentType())).count();
        Integer transferLimit = transferLimitApprovals == null ? null : transferLimitApprovals.limit(session.barId());
        String approvalId = null;
        if (transferLimit != null && transferCount >= transferLimit) {
            approvalId = transferLimitApprovals.consume(session.id(), targetTable.id());
            if (approvalId == null) {
                String pending = transferLimitApprovals.pendingReview(session.id());
                if (pending != null) {
                    throw ApiException.conflict("BAR_TRANSFER_LIMIT_APPROVAL_PENDING", "本会话超限转台申请正在等待主管审批，审批单号：" + pending);
                }
                String reviewId = transferLimitApprovals.request(session, sourceTable, targetTable, transferCount, transferLimit,
                        requireText(actual.reason(), "reason"), actual.idempotencyKey());
                throw ApiException.conflict("BAR_TRANSFER_LIMIT_APPROVAL_REQUIRED", "本会话已转台 " + transferCount + " 次，达到本酒吧上限 "
                        + transferLimit + " 次，须主管审批后才能继续转台，已提交审批，审批单号：" + reviewId);
            }
        }
        // 第十批 TK-27-R2（BSM L1079「原台随转台成功立即释放，可供其他客人预订或开台」）：源台直接回空闲，不经待清台。
        // 复核 money B1（BSM L1079「单台转台与合并台组转台同样适用」）：合并台组整体转台时组内被并原台一并释放。
        repository.saveTable(tableWithStatus(sourceTable, "active", now));
        for (String childId : oldChain) {
            repository.findTableSessionById(childId).flatMap(child -> repository.findTableById(child.tableId()))
                    .ifPresent(childTable -> repository.saveTable(tableWithStatus(childTable, "active", now)));
        }
        repository.saveTable(tableWithStatus(targetTable, "opened", now));
        // 2c-5：DB 级乐观锁 CAS（替代仅内存比对的 requireSessionVersion），防并发转台双重占用。
        BarTableSessionRecord updated = sessionMovedToTable(session, targetTable.id(), targetTable.minConsumptionCent(),
                targetTable.allowedPassFreeGuestCount(), targetStaff, now);
        if (!repository.updateTableSessionIfVersionMatches(updated, session.sessionVersion())) {
            throw ApiException.conflict("BAR_TABLE_SESSION_VERSION_CONFLICT", "台位会话已被并发变更，请刷新后重试");
        }
        if (serviceResponsibilities != null) serviceResponsibilities.recordTransfer(session, updated, now, "transfer:" + actual.idempotencyKey());
        for (String childId : oldChain) {
            BarTableSessionRecord child = repository.findTableSessionById(childId).orElseThrow();
            if (!repository.updateTableSessionIfVersionMatches(sessionWithStatus(child, "merged_transferred", now), child.sessionVersion())) {
                throw ApiException.conflict("BAR_TABLE_SESSION_VERSION_CONFLICT", "台位会话已被并发变更，请刷新后重试");
            }
        }
        // 第十批 TK-24-R3（BSM L1062「转台按目标台的最低消费进度判断」）：按目标台阈值重判定金。
        if (depositSettlements != null) depositSettlements.evaluate(session.id());
        BarTableSessionAdjustmentRecord transferred = repository.saveTableSessionAdjustment(newAdjustment(
                "transfer",
                updated,
                null,
                null,
                sourceTable.id(),
                targetTable.id(),
                thresholdBefore,
                targetTable.minConsumptionCent(),
                null,
                0L,
                0L,
                0L,
                requireText(actual.reason(), "reason"),
                requestedBy,
                targetTable.minConsumptionCent() > session.minConsumptionSnapshotCent(),
                actual.idempotencyKey(),
                safeList(actual.evidenceAttachmentIds()),
                withTransferLimit(withInviteCapacity(transferSnapshot(session, updated, oldChain, now), inviteBefore, inviteAfter, inviteOccupied),
                        transferCount, transferLimit, approvalId)
        ));
        if (approvalId != null) transferLimitApprovals.linkAdjustment(approvalId, transferred.id());
        return transferred;
    }

    /** 第十八批 AB 段第 190 条 190-R3：撤销转台的商户闸（BarService 在幂等之前调用）。 */
    void requireSessionInScope(String sessionId) {
        checkMerchantOwnership(repository.findTableSessionById(sessionId)
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_SESSION_NOT_FOUND", "台位就餐会话不存在或已结束")).merchantId());
    }

    /**
     * 第十八批 AB 段第 190 条 190-R3（BSM:1079「撤销转台：仅当转台后未新增邀请、未发生邀请接受、成员入场或移出，也未新增点单、付款、退款等账单或资金记录时，
     * 方可按转台前快照恢复原台位、邀请关系、成员归属、可邀请人数、最低消费额和消费进度，并完整留痕；符合条件的撤销不得以新建单据冒充回退」「撤销转台前，
     * 还必须确认转台前涉及的全部原台均未被其他会话重新预订或开台」「再次转台、并台、拆台或任何邀请、成员、订单、付款、退款变化，均属于后续变化。撤销只能
     * 恢复最近一次仍满足条件的完整快照，不得跨层覆盖历史」；ENUM:114 同句；BSM:1062「撤销转台不得覆盖已经发生的资金记录」；决策台账 DEC-R6-19「撤销转台＝
     * 按原路回退到转台前的台位与进度并留痕，不得以新建单据代替回退」）：
     * 只撤本会话最近一次转台——其后有任何调整留痕（含撤销、并台、拆台）或会话版本已不是转台后的版本（服务交接等也抬版本）即 409 BAR_TRANSFER_UNDO_NOT_LATEST；
     * 以转台时刻为界，台组（含整体转台前旧链）有订单、明细、作废、账单、付款、退款、定金退款应付或邀请、成员变化即 409 BAR_TRANSFER_UNDO_BLOCKED；
     * 原台与旧链各台锁行后须空闲且无有效预留，否则 409 BAR_TRANSFER_UNDO_TABLE_OCCUPIED（停用台位同样算被占）。通过后旧链子会话回到并台，根会话按快照
     * 回原台、低消与可邀请人数快照、服务人，原台开台、目标台回空闲，另记一条 transfer_undo 留痕；原转台留痕、订单与资金单据不动，不重判定金，已转次数不减。
     */
    BarTableSessionAdjustmentRecord undoTableTransfer(String sessionId, BarTableTransferUndoRequest request) {
        BarTableTransferUndoRequest actual = requireRequest(request);
        String reason = requireText(actual.reason(), "reason");
        repository.lockTableSession(sessionId);
        BarTableSessionRecord session = requireOpenTableSession(sessionId);
        requireSessionVersion(session, actual.sessionVersion());
        BarTableSessionAdjustmentRecord transfer = repository.listTableSessionAdjustments(session.id()).stream().findFirst()
                .filter(adjustment -> "transfer".equals(adjustment.adjustmentType())).orElse(null);
        JsonNode snapshot = transfer == null ? null : readSnapshot(transfer.snapshotJson());
        if (snapshot == null || session.sessionVersion() != snapshot.path("version_after").asLong()) {
            throw ApiException.conflict("BAR_TRANSFER_UNDO_NOT_LATEST",
                    "撤销只能恢复本会话最近一次转台；该次转台已撤销，或其后已有再次转台、并台、拆台或服务交接，不能撤销");
        }
        if (repository.tableSessionChangedSince(repository.familySessionIds(session.id(), true),
                Instant.parse(snapshot.path("transferred_at").asText()))) {
            throw ApiException.conflict("BAR_TRANSFER_UNDO_BLOCKED", "转台后已有点单、付款、退款或邀请、成员变化，不能撤销；如需回原台请重新转台");
        }
        List<String> chain = new ArrayList<>();
        snapshot.path("transferred_chain").forEach(id -> chain.add(id.asText()));
        List<BarTableRecord> originals = new ArrayList<>(List.of(freeOriginalTable(transfer.fromTableId())));
        for (String childId : chain) {
            originals.add(freeOriginalTable(repository.findTableSessionById(childId).orElseThrow().tableId()));
        }
        BarTableRecord current = repository.findTableById(session.tableId()).orElseThrow();
        long thresholdBefore = BarMinSpend.thresholdCent(repository, session.id());
        int inviteBefore = BarInvitationQuota.capacity(repository, session.id());
        Instant now = Instant.now();
        for (String childId : chain) {
            BarTableSessionRecord child = repository.findTableSessionById(childId).orElseThrow();
            if (!repository.updateTableSessionIfVersionMatches(sessionWithStatus(child, "merged", now), child.sessionVersion())) {
                throw versionConflict();
            }
        }
        JsonNode staffBefore = snapshot.path("service_staff_before");
        BarTableSessionRecord restored = sessionMovedToTable(session, transfer.fromTableId(),
                snapshot.path("min_consumption_snapshot_before_cent").asLong(), snapshot.path("invite_capacity_snapshot_before").asInt(),
                staffBefore.isNull() ? null : staffBefore.asText(), now);
        if (!repository.updateTableSessionIfVersionMatches(restored, session.sessionVersion())) {
            throw versionConflict();
        }
        originals.forEach(table -> repository.saveTable(tableWithStatus(table, "opened", now)));
        repository.saveTable(tableWithStatus(current, "active", now));
        String key = requireText(actual.idempotencyKey(), "idempotency_key");
        if (serviceResponsibilities != null) serviceResponsibilities.recordTransferUndo(restored, now, "transfer_undo:" + key);
        String base = sessionSnapshot(session, restored);
        String undoSnapshot = base.substring(0, base.length() - 1) + ",\"undone_adjustment_id\":\"" + jsonText(transfer.id())
                + "\",\"restored_chain\":" + snapshot.path("transferred_chain")
                + ",\"min_consumption_snapshot_before_cent\":" + session.minConsumptionSnapshotCent()
                + ",\"min_consumption_snapshot_after_cent\":" + restored.minConsumptionSnapshotCent()
                + ",\"invite_capacity_snapshot_before\":" + session.allowedPassFreeGuestCountSnapshot()
                + ",\"invite_capacity_snapshot_after\":" + restored.allowedPassFreeGuestCountSnapshot()
                + ",\"service_staff_before\":" + jsonTextOrNull(session.serviceStaffId())
                + ",\"service_staff_after\":" + jsonTextOrNull(restored.serviceStaffId()) + "}";
        return repository.saveTableSessionAdjustment(newAdjustment(
                "transfer_undo",
                restored,
                null,
                null,
                current.id(),
                transfer.fromTableId(),
                thresholdBefore,
                BarMinSpend.thresholdCent(repository, session.id()),
                null,
                0L,
                0L,
                0L,
                reason,
                authorizationService.currentActor().id(),
                false,
                key,
                List.of(),
                withInviteCapacity(undoSnapshot, inviteBefore, BarInvitationQuota.capacity(repository, session.id()),
                        BarInvitationQuota.members(repository, session.id()).size())
        ));
    }

    /** 190-R3：锁原台行后须空闲且没有被有效预留占着（同订台占台 holdTable 的锁行与 heldByOther）；已开台、待清台、停用或被预留都算被占。 */
    private BarTableRecord freeOriginalTable(String tableId) {
        repository.lockTable(tableId);
        BarTableRecord table = repository.findTableById(tableId)
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "原台位不存在或已被删除"));
        if (!"active".equals(table.status()) || repository.findHeldReservationId(tableId).isPresent()) {
            throw ApiException.conflict("BAR_TRANSFER_UNDO_TABLE_OCCUPIED", "转台前的原台已被其他客人预订、开台或已停用，不能撤销");
        }
        return table;
    }

    private static final ObjectMapper SNAPSHOT_JSON = new ObjectMapper();

    private static JsonNode readSnapshot(String snapshotJson) {
        try {
            return SNAPSHOT_JSON.readTree(snapshotJson);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("转台留痕快照无法解析", e);
        }
    }

    private static String jsonTextOrNull(String value) {
        return value == null ? "null" : "\"" + jsonText(value) + "\"";
    }

    BarTableSessionAdjustmentRecord mergeTableSessions(String primarySessionId, BarTableMergeRequest request) {
        BarTableMergeRequest actual = requireRequest(request);
        BarTableSessionRecord primary = requireOpenTableSession(primarySessionId);
        checkMerchantOwnership(primary.merchantId());
        BarTableSessionRecord merged = requireOpenTableSession(requireText(actual.mergedSessionId(), "merged_session_id"));
        checkMerchantOwnership(merged.merchantId());
        requireSessionVersion(primary, actual.primarySessionVersion());
        requireSessionVersion(merged, actual.mergedSessionVersion());
        if (!primary.barId().equals(merged.barId())
                || !Objects.equals(primary.merchantId(), merged.merchantId())
                || !primary.businessDate().equals(merged.businessDate())) {
            throw ApiException.conflict("BAR_SCOPE_MISMATCH", "并台仅限同酒吧、同商户、同营业日的台位会话");
        }
        String requestedBy = authorizationService.currentActor().id();
        BarTableRecord primaryTable = repository.findTableById(primary.tableId())
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "主台位不存在或已被删除"));
        BarTableRecord mergedTable = repository.findTableById(merged.tableId())
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_NOT_FOUND", "被并台位不存在或已被删除"));
        // 第十批 TK-24-R2（BSM L1079「合并后的……最低消费额，分别按两侧所包含全部原台的对应数值相加计算」；DEC-SEAT-MERGE-001）：
        // 合并前先各取两侧台组阈值（并台后 family 已含被并侧，不能再分开取）。
        long thresholdBefore = BarMinSpend.thresholdCent(repository, primary.id());
        long thresholdAfter = thresholdBefore + BarMinSpend.thresholdCent(repository, merged.id());
        // 第十八批 S 段第 167 条 167-R1（BSM:1079「合并后的可邀请人数……按两侧所包含全部原台的对应数值相加计算」「记录内容包括……操作前后可邀请人数」）：
        // 并台本身不校验名额（两侧各自不超额，相加也不超），只留痕前后可邀请人数与已占人数。
        int inviteBefore = BarInvitationQuota.capacity(repository, primary.id());
        int inviteAfter = inviteBefore + BarInvitationQuota.capacity(repository, merged.id());
        int inviteOccupied = BarInvitationQuota.members(repository, primary.id()).size()
                + BarInvitationQuota.members(repository, merged.id()).size();
        Instant now = Instant.now();
        // 2c-5：两个 session 均走 DB 级乐观锁 CAS，防并发合台重复占用。
        BarTableSessionRecord updatedPrimary = sessionWithNextVersion(primary, now);
        if (!repository.updateTableSessionIfVersionMatches(updatedPrimary, primary.sessionVersion())) {
            throw ApiException.conflict("BAR_TABLE_SESSION_VERSION_CONFLICT", "台位会话已被并发变更，请刷新后重试");
        }
        if (!repository.updateTableSessionIfVersionMatches(sessionMergedInto(merged, primary.id(), now), merged.sessionVersion())) {
            throw ApiException.conflict("BAR_TABLE_SESSION_VERSION_CONFLICT", "台位会话已被并发变更，请刷新后重试");
        }
        if (serviceResponsibilities != null) serviceResponsibilities.recordMerge(updatedPrimary, merged, now, "merge:" + actual.idempotencyKey());
        // 第十批 TK-27-R2（BSM L1058「并台期间全部原台位保持已开台并归属该合并台组」）：被并台位不再置待清台，关台时一并处理。
        // 第十批 TK-24-R3（BSM L1062「并台按合并台的合计最低消费进度判断」）：按合计阈值重判链内各笔定金。
        if (depositSettlements != null) depositSettlements.evaluate(primary.id());
        return repository.saveTableSessionAdjustment(newAdjustment(
                "merge",
                updatedPrimary,
                merged.id(),
                primary.id(),
                mergedTable.id(),
                primaryTable.id(),
                thresholdBefore,
                thresholdAfter,
                null,
                0L,
                0L,
                0L,
                requireText(actual.reason(), "reason"),
                requestedBy,
                false,
                actual.idempotencyKey(),
                safeList(actual.evidenceAttachmentIds()),
                withInviteCapacity(sessionSnapshot(primary, updatedPrimary), inviteBefore, inviteAfter, inviteOccupied)
        ));
    }

    /**
     * 第十批 TK-27-R3：拆台（BSM L1079 拆台整段；BSM L1062「拆台时，各笔尚未处置定金……再按该结果台位或台组的最低消费进度判断」；
     * DEC-R6-19、DEC-R8-95 一次性成功或整体失败）。
     *
     * <ul>
     *   <li>mode=last_merge：按最近一次并台记录拆回该次并台前的两侧台组（被并侧连同其自身子树整体拆出）；
     *       single：任选一张原台单独拆出，其直接子节点改指其父＝压缩只剩一侧的空层级；all：一次把全部原台同时拆开。</li>
     *   <li>只允许拆 status='merged' 的节点；整体转台前的旧链（merged_transferred）拒绝（「后续拆台只处理该次转台之后新形成的并台关系」）。</li>
     *   <li>并台期间在台组台位上产生、但没有会话归属的订单，须由 order_assignments 人工明确归属并留痕，否则不得拆台。</li>
     *   <li>第十八批 T 段第 167 条 167-R3a：并台期间新发出、尚未分配的邀请及其已接受、已入场成员（开卡人除外），须由 invitation_assignments、
     *       member_assignments 逐一分配到当前合并台的某一张原台并留痕，否则不得拆台；分配过的不再要求。</li>
     *   <li>拆出会话恢复 open、脱离来源树、台位保持已开台；阈值/进度由台组动态求和自然重算（拆出台恢复其并入前冻结的低消快照）；
     *       各结果台组各判一次定金；低消不足不阻断。</li>
     * </ul>
     */
    BarTableSessionAdjustmentRecord splitTableSessions(String primarySessionId, BarTableSplitRequest request) {
        BarTableSplitRequest actual = requireRequest(request);
        BarTableSessionRecord primary = requireOpenTableSession(primarySessionId);
        checkMerchantOwnership(primary.merchantId());
        // 第十八批 S 段第 167 条 167-R2：先锁主会话（台组根）行，与台组内的邀请接受、入场名额校验串行。
        repository.lockTableSession(primary.id());
        requireSessionVersion(primary, actual.primarySessionVersion());
        String mode = trimToDefault(actual.mode(), "last_merge");
        if (!List.of("last_merge", "single", "all").contains(mode)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "拆台方式须为 last_merge / single / all");
        }
        String requestedBy = authorizationService.currentActor().id();
        List<String> family = repository.familySessionIds(primary.id(), false);
        List<String> children = family.stream().filter(id -> !id.equals(primary.id())).toList();
        List<String> transferred = repository.familySessionIds(primary.id(), true).stream()
                .filter(id -> !family.contains(id)).toList();
        String splitSessionId = trimToNull(actual.splitSessionId());
        if ("single".equals(mode)) {
            requireText(splitSessionId, "split_session_id");
            if (transferred.contains(splitSessionId)) {
                throw historicalChain();
            }
            if (!children.contains(splitSessionId)) {
                throw ApiException.badRequest("VALIDATION_FAILED", "拆出的原台不在当前合并台组内");
            }
        }
        if (children.isEmpty()) {
            if (!transferred.isEmpty()) {
                throw historicalChain();
            }
            throw ApiException.conflict("BAR_SPLIT_NOTHING_TO_SPLIT", "当前会话不是合并台组，无可拆出的原台");
        }
        List<String> roots = switch (mode) {
            case "single" -> List.of(splitSessionId);
            case "all" -> children;
            default -> List.of(family.stream()
                    .flatMap(id -> repository.listTableSessionAdjustments(id).stream())
                    .filter(adj -> "merge".equals(adj.adjustmentType()) && children.contains(adj.sourceSessionId()))
                    .reduce((a, b) -> b.createdAt().isBefore(a.createdAt()) ? a : b)
                    .map(BarTableSessionAdjustmentRecord::sourceSessionId)
                    .orElseThrow(() -> ApiException.conflict("BAR_SPLIT_MERGE_RECORD_MISSING", "找不到最近一次并台记录，不能按并台记录拆回")));
        };

        // 订单归属：台组台位上开台期间产生、但没有会话归属的订单，须先人工明确归属并留痕。
        List<BarTableSessionRecord> familySessions = family.stream()
                .map(repository::findTableSessionById).flatMap(Optional::stream).toList();
        Instant since = familySessions.stream().map(BarTableSessionRecord::openedAt).min(Comparator.naturalOrder())
                .orElse(primary.openedAt());
        Map<String, String> assignments = parseAssignments(actual.orderAssignments(), "order_id", "orderId", family, "订单");
        Map<String, String> invitationAssignments =
                parseAssignments(actual.invitationAssignments(), "reservation_id", "reservationId", family, "邀请");
        Map<String, String> memberAssignments = parseAssignments(actual.memberAssignments(), "member_id", "memberId", family, "成员");
        List<BarOrderRecord> orphans = repository.listOrdersWithoutSession(
                familySessions.stream().map(BarTableSessionRecord::tableId).toList(), since);
        List<String> missing = orphans.stream().map(BarOrderRecord::id).filter(id -> !assignments.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            throw ApiException.conflict("BAR_SPLIT_ORDER_ATTRIBUTION_REQUIRED",
                    "以下订单无法确认归属，须先人工明确归属并留痕后才能拆台：" + String.join("、", missing));
        }
        // 第十八批 T 段第 167 条 167-R3a（BSM:1079「并台期间新发出的邀请，以及由这些邀请形成的已接受成员、已入场成员，在首次拆台前由授权人员逐一
        // 分配到当前合并台所包含的某一张原台并留痕；已入场成员只调整所属原台，不得被移出，已占名额不得释放」「一次全部拆开必须先完成全部邀请、成员……
        // 归属分配及逐台名额校验，再一次性成功或整体失败」；ENUM:114 同句）：台组（含整体转台前旧链）各订台中并台期间发出、尚未分配的邀请及其成员
        // （开卡人除外）须在本次拆台请求里逐一分配，缺一即 409；分配写在名额校验之前，超额时随事务整笔回滚。
        List<String> chain = repository.familySessionIds(primary.id(), true);
        List<String> pendingInvitations = repository.listMergePendingInvitationReservationIds(chain);
        List<String> pendingMembers = repository.listMergePendingInvitationMembers(chain);
        List<String> unassigned = new ArrayList<>();
        List<String> unassignedInvitations = pendingInvitations.stream().filter(id -> !invitationAssignments.containsKey(id)).toList();
        List<String> unassignedMembers = pendingMembers.stream().filter(id -> !memberAssignments.containsKey(id)).toList();
        if (!unassignedInvitations.isEmpty()) {
            unassigned.add("邀请（订台）" + String.join("、", unassignedInvitations));
        }
        if (!unassignedMembers.isEmpty()) {
            unassigned.add("成员" + String.join("、", unassignedMembers));
        }
        if (!unassigned.isEmpty()) {
            throw ApiException.conflict("BAR_SPLIT_INVITATION_ASSIGNMENT_REQUIRED",
                    "以下并台期间新发出的邀请及其已接受、已入场成员，须先由授权人员逐一分配到当前合并台的某一张原台后才能拆台："
                            + String.join("；", unassigned));
        }
        String key = requireText(actual.idempotencyKey(), "idempotency_key");
        for (BarOrderRecord orphan : orphans) {
            String sessionId = assignments.get(orphan.id());
            repository.saveOrderServiceSource(orphan.id(), sessionId);
            recordAttributed("bar.table_session.order_attributed", "bar_order", orphan.id(), key, sessionId, primary.id());
        }
        for (String reservationId : pendingInvitations) {
            String sessionId = invitationAssignments.get(reservationId);
            repository.assignInvitationSession(reservationId, sessionId);
            recordAttributed("bar.table_session.invitation_assigned", "bar_reservation", reservationId, key, sessionId, primary.id());
        }
        for (String memberId : pendingMembers) {
            String sessionId = memberAssignments.get(memberId);
            repository.assignInvitationMemberSession(memberId, sessionId);
            recordAttributed("bar.table_session.member_assigned", "bar_reservation_invitation_member", memberId, key, sessionId,
                    primary.id());
        }

        long thresholdBefore = BarMinSpend.thresholdCent(repository, primary.id());
        Instant now = Instant.now();
        BarTableSessionRecord updatedPrimary = sessionWithNextVersion(primary, now);
        if (!repository.updateTableSessionIfVersionMatches(updatedPrimary, primary.sessionVersion())) {
            throw versionConflict();
        }
        List<BarTableSessionRecord> restored = new ArrayList<>();
        for (String rootId : roots) {
            BarTableSessionRecord root = repository.findTableSessionById(rootId).orElseThrow();
            if ("single".equals(mode)) {
                // 压缩空层级：拆出节点的直接子节点改指其父，留在剩余合并台组内。
                for (BarTableSessionRecord child : familySessions) {
                    if (rootId.equals(child.sourceSessionId()) && "merged".equals(child.status())) {
                        BarTableSessionRecord current = repository.findTableSessionById(child.id()).orElseThrow();
                        if (!repository.updateTableSessionIfVersionMatches(
                                sessionRelinked(current, root.sourceSessionId(), now), current.sessionVersion())) {
                            throw versionConflict();
                        }
                    }
                }
            }
            BarTableSessionRecord reopened = sessionRelinked(root, null, now);
            if (!repository.updateTableSessionIfVersionMatches(reopened, root.sessionVersion())) {
                throw versionConflict();
            }
            restored.add(reopened);
        }
        // 第十八批 S 段第 167 条 167-R2（BSM:1079「分别按本次拆台后形成的每个独立原台或合并台组的可邀请人数，校验其“已接受但尚未入场成员数＋
        // 已入场成员数”；任一拆分结果超额即阻断拆台，系统不得自动移出成员或释放名额」「一次全部拆开必须先完成……逐台名额校验，再一次性成功或
        // 整体失败，不得部分拆开」；ENUM:114 同句）：重新挂接后逐个结果台组（剩余主台组与各拆出台组）计名额与已占（成员按其订台所属会话归原台），
        // 任一超额即 409，整笔（含订单归属）在 BarService.splitTableSessions 的事务内回滚。
        List<BarTableSessionRecord> results = new ArrayList<>(restored);
        results.addFirst(updatedPrimary);
        List<String> inviteResults = new ArrayList<>();
        for (BarTableSessionRecord result : results) {
            int capacity = BarInvitationQuota.capacity(repository, result.id());
            int occupied = BarInvitationQuota.members(repository, result.id()).size();
            if (occupied > capacity) {
                throw ApiException.conflict("BAR_SPLIT_INVITATION_OVER_CAPACITY", "拆台后台位 "
                        + repository.findTableById(result.tableId()).orElseThrow().tableName() + " 已接受未入场与已入场共 " + occupied
                        + " 人，超过可邀请人数 " + capacity + " 人，须由开卡人先移出未入场的被邀请人");
            }
            inviteResults.add("{\"session_id\":\"" + jsonText(result.id()) + "\",\"table_id\":\"" + jsonText(result.tableId())
                    + "\",\"invite_capacity\":" + capacity + ",\"invite_occupied\":" + occupied + "}");
        }
        if (serviceResponsibilities != null) serviceResponsibilities.recordSplit(restored, now, "split:" + key);
        // 定金随结果台组重判（BSM L1062）；低消不足不阻断。
        if (depositSettlements != null) {
            depositSettlements.evaluate(primary.id());
            restored.forEach(session -> depositSettlements.evaluate(session.id()));
        }
        return repository.saveTableSessionAdjustment(newAdjustment(
                "split",
                updatedPrimary,
                roots.size() == 1 ? roots.getFirst() : null,
                primary.id(),
                primary.tableId(),
                restored.getFirst().tableId(),
                thresholdBefore,
                BarMinSpend.thresholdCent(repository, primary.id()),
                null,
                0L,
                0L,
                0L,
                requireText(actual.reason(), "reason"),
                requestedBy,
                false,
                key,
                safeList(actual.evidenceAttachmentIds()),
                splitSnapshot(primary, updatedPrimary, mode, roots, familySessions, assignments, invitationAssignments,
                        memberAssignments, inviteResults)
        ));
    }

    private static ApiException historicalChain() {
        return ApiException.conflict("BAR_SPLIT_HISTORICAL_CHAIN", "整体转台前的旧并台组已退出当前有效并台链，不得再拆出其原台");
    }

    private static ApiException versionConflict() {
        return ApiException.conflict("BAR_TABLE_SESSION_VERSION_CONFLICT", "台位会话已被并发变更，请刷新后重试");
    }

    private static List<Map<String, Object>> safeAssignments(List<Map<String, Object>> assignments) {
        return assignments == null ? List.of() : assignments;
    }

    /** 拆台请求里的人工归属 [{idKey, session_id}]：会话须在当前合并台组内，否则 400；请求里多出的条目忽略（只写待归属项）。 */
    private static Map<String, String> parseAssignments(List<Map<String, Object>> items, String idKey, String camelKey,
            List<String> family, String label) {
        Map<String, String> parsed = new LinkedHashMap<>();
        for (Map<String, Object> item : safeAssignments(items)) {
            String sessionId = requireItemText(item, "session_id", "sessionId");
            if (!family.contains(sessionId)) {
                throw ApiException.badRequest("VALIDATION_FAILED", label + "归属的会话不在当前合并台组内：" + sessionId);
            }
            parsed.put(requireItemText(item, idKey, camelKey), sessionId);
        }
        return parsed;
    }

    /** 拆台人工归属逐条留痕（订单、邀请、成员）。 */
    private void recordAttributed(String event, String businessType, String businessId, String key, String sessionId,
            String primarySessionId) {
        if (auditEvents != null) {
            auditEvents.recordSuccess(event, "bar.table_session.split", businessType, businessId, null, key,
                    Map.of("session_id", sessionId, "split_session_id", primarySessionId));
        }
    }

    /** 拆出：status 回 open、脱离来源树（source=null）、closed_at 清空；压缩层级：只改 source 指向。 */
    private BarTableSessionRecord sessionRelinked(BarTableSessionRecord session, String sourceSessionId, Instant now) {
        boolean reopen = sourceSessionId == null;
        return new BarTableSessionRecord(
                session.id(), session.barId(), session.merchantId(), session.businessDate(), session.tableId(),
                session.reservationId(), session.customerId(), session.guestCount(), session.minConsumptionSnapshotCent(),
                session.allowedPassFreeGuestCountSnapshot(), session.salesStaffId(), session.serviceStaffId(), session.guestSource(),
                reopen ? "open" : session.status(), session.openedAt(), reopen ? null : session.closedAt(),
                sourceSessionId, session.sessionVersion() + 1, session.createdAt(), now);
    }

    /**
     * 拆台快照：拆前并台树、拆台方式、拆出会话与人工订单归属；167-R2 加记各结果台组的可邀请人数与已占人数（只读留痕）；
     * 167-R3a 加记邀请与成员的原台分配。
     */
    private String splitSnapshot(BarTableSessionRecord before, BarTableSessionRecord after, String mode, List<String> roots,
            List<BarTableSessionRecord> familySessions, Map<String, String> assignments, Map<String, String> invitationAssignments,
            Map<String, String> memberAssignments, List<String> inviteResults) {
        String base = sessionSnapshot(before, after);
        String tree = familySessions.stream()
                .map(s -> "{\"id\":\"" + jsonText(s.id()) + "\",\"source_session_id\":"
                        + (s.sourceSessionId() == null ? "null" : "\"" + jsonText(s.sourceSessionId()) + "\"") + "}")
                .reduce((a, b) -> a + "," + b).orElse("");
        String rootList = roots.stream().map(id -> "\"" + jsonText(id) + "\"").reduce((a, b) -> a + "," + b).orElse("");
        return base.substring(0, base.length() - 1) + ",\"mode\":\"" + jsonText(mode) + "\",\"split_session_ids\":[" + rootList
                + "],\"tree_before\":[" + tree + "],\"order_assignments\":[" + pairs(assignments, "order_id")
                + "],\"invitation_assignments\":[" + pairs(invitationAssignments, "reservation_id")
                + "],\"member_assignments\":[" + pairs(memberAssignments, "member_id") + "],\"invite_results\":["
                + String.join(",", inviteResults) + "]}";
    }

    private static String pairs(Map<String, String> assignments, String idKey) {
        return assignments.entrySet().stream()
                .map(e -> "{\"" + idKey + "\":\"" + jsonText(e.getKey()) + "\",\"session_id\":\"" + jsonText(e.getValue()) + "\"}")
                .reduce((a, b) -> a + "," + b).orElse("");
    }

    private BarTableSessionRecord requireOpenTableSession(String sessionId) {
        BarTableSessionRecord session = repository.findTableSessionById(sessionId)
                .orElseThrow(() -> ApiException.notFound("BAR_TABLE_SESSION_NOT_FOUND", "台位就餐会话不存在或已结束"));
        if (!"open".equals(session.status())) {
            throw ApiException.conflict("BAR_TABLE_SESSION_NOT_ACTIVE", "台位会话不在开台状态");
        }
        return session;
    }

    private void requireSessionVersion(BarTableSessionRecord session, Long expectedVersion) {
        if (expectedVersion == null || expectedVersion != session.sessionVersion()) {
            throw ApiException.conflict("BAR_TABLE_SESSION_VERSION_CONFLICT", "台位会话版本已变化，请刷新后重试");
        }
    }

    private void checkMerchantOwnership(String resourceMerchantId) {
        Optional<String> scope = authorizationService.currentMerchantScope();
        if (scope.isPresent() && !scope.get().equals(resourceMerchantId)) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
    }

    /**
     * ROOT-03-R19（ENUM 第 100 行「一个台位同一时刻只能存在一笔有效预留（排他锁，不是展示标记）……已预留只能经取消订台、超时释放、到店开台三条路径退出」）：
     * 台位正被有效预留占着时，只有带上占台的那笔订台到店开台才放行；散客开台、带别的订台号或转台转入都拒绝。
     */
    private void requireNotHeldByOther(String tableId, String reservationId) {
        repository.findHeldReservationId(tableId).filter(held -> !held.equals(reservationId)).ifPresent(held -> {
            throw ApiException.conflict("BAR_TABLE_ALREADY_RESERVED", "该台位已被预订占用；客人到店开台请填写该台位的订台号");
        });
    }

    private BarTableRecord tableWithStatus(BarTableRecord table, String status, Instant updatedAt) {
        return new BarTableRecord(
                table.id(),
                table.barId(),
                table.merchantId(),
                table.tableCode(),
                table.tableName(),
                table.tableType(),
                table.capacity(),
                table.allowedPassFreeGuestCount(),
                table.minConsumptionCent(),
                table.currency(),
                status,
                table.createdAt(),
                updatedAt
        );
    }

    /** 转台：会话的台位、低消与可邀请人数快照、服务人换成给定值（版本 +1）；190-R3 撤销转台按转台前快照取值同用。 */
    private BarTableSessionRecord sessionMovedToTable(BarTableSessionRecord session, String tableId, long minConsumptionCent,
            int allowedPassFreeGuestCount, String serviceStaffId, Instant now) {
        return new BarTableSessionRecord(
                session.id(),
                session.barId(),
                session.merchantId(),
                session.businessDate(),
                tableId,
                session.reservationId(),
                session.customerId(),
                session.guestCount(),
                minConsumptionCent,
                allowedPassFreeGuestCount,
                session.salesStaffId(),
                serviceStaffId,
                session.guestSource(),
                session.status(),
                session.openedAt(),
                session.closedAt(),
                session.sourceSessionId(),
                session.sessionVersion() + 1,
                session.createdAt(),
                now
        );
    }

    private BarTableSessionRecord sessionWithNextVersion(BarTableSessionRecord session, Instant now) {
        return new BarTableSessionRecord(
                session.id(),
                session.barId(),
                session.merchantId(),
                session.businessDate(),
                session.tableId(),
                session.reservationId(),
                session.customerId(),
                session.guestCount(),
                session.minConsumptionSnapshotCent(),
                session.allowedPassFreeGuestCountSnapshot(),
                session.salesStaffId(),
                session.serviceStaffId(),
                session.guestSource(),
                session.status(),
                session.openedAt(),
                session.closedAt(),
                session.sourceSessionId(),
                session.sessionVersion() + 1,
                session.createdAt(),
                now
        );
    }

    private BarTableSessionRecord sessionMergedInto(BarTableSessionRecord session, String primarySessionId, Instant now) {
        return new BarTableSessionRecord(
                session.id(),
                session.barId(),
                session.merchantId(),
                session.businessDate(),
                session.tableId(),
                session.reservationId(),
                session.customerId(),
                session.guestCount(),
                session.minConsumptionSnapshotCent(),
                session.allowedPassFreeGuestCountSnapshot(),
                session.salesStaffId(),
                session.serviceStaffId(),
                session.guestSource(),
                "merged",
                session.openedAt(),
                now,
                primarySessionId,
                session.sessionVersion() + 1,
                session.createdAt(),
                now
        );
    }

    /** 第十批 TK-24-R2：整体转台后旧链子会话改 merged_transferred（版本 +1，CAS 写入）。 */
    private BarTableSessionRecord sessionWithStatus(BarTableSessionRecord session, String status, Instant now) {
        return new BarTableSessionRecord(
                session.id(), session.barId(), session.merchantId(), session.businessDate(), session.tableId(),
                session.reservationId(), session.customerId(), session.guestCount(), session.minConsumptionSnapshotCent(),
                session.allowedPassFreeGuestCountSnapshot(), session.salesStaffId(), session.serviceStaffId(), session.guestSource(), status,
                session.openedAt(), session.closedAt(), session.sourceSessionId(), session.sessionVersion() + 1,
                session.createdAt(), now);
    }

    /**
     * 转台快照：在会话快照上追加转台前旧并台链（只读留痕，供「撤销转台」整笔恢复）。
     * 第十八批 AB 段第 190 条 190-R3（BSM:1079「方可按转台前快照恢复原台位……可邀请人数、最低消费额」）：再记转台时刻（撤销以此为界判后续变化，
     * 早于随后的定金重判）与根会话转台前的低消快照、可邀请人数快照、服务人。
     */
    private String transferSnapshot(BarTableSessionRecord before, BarTableSessionRecord after, List<String> oldChain, Instant transferredAt) {
        String base = sessionSnapshot(before, after);
        String chain = oldChain.stream().map(id -> "\"" + jsonText(id) + "\"").reduce((a, b) -> a + "," + b).orElse("");
        return base.substring(0, base.length() - 1) + ",\"transferred_chain\":[" + chain + "],\"transferred_at\":\"" + transferredAt
                + "\",\"min_consumption_snapshot_before_cent\":" + before.minConsumptionSnapshotCent()
                + ",\"invite_capacity_snapshot_before\":" + before.allowedPassFreeGuestCountSnapshot()
                + ",\"service_staff_before\":" + jsonTextOrNull(before.serviceStaffId()) + "}";
    }

    /** 第十八批 S 段第 167 条 167-R1（BSM:1079「记录内容包括……操作前后可邀请人数……邀请与成员归属」）：快照追加前后可邀请人数与已占人数。 */
    private static String withInviteCapacity(String snapshot, int before, int after, int occupied) {
        return snapshot.substring(0, snapshot.length() - 1) + ",\"invite_capacity_before\":" + before
                + ",\"invite_capacity_after\":" + after + ",\"invite_occupied\":" + occupied + "}";
    }

    /** 第十八批 AB 段第 190 条 190-R2：快照追加本次转台前已转次数、本酒吧上限与用掉的超限转台申请编号（未设闸或未用为 null）。 */
    private static String withTransferLimit(String snapshot, int count, Integer limit, String approvalId) {
        return snapshot.substring(0, snapshot.length() - 1) + ",\"transfer_count\":" + count + ",\"transfer_limit\":" + limit
                + ",\"transfer_limit_approval_id\":" + (approvalId == null ? "null" : "\"" + jsonText(approvalId) + "\"") + "}";
    }

    private BarTableSessionAdjustmentRecord newAdjustment(
            String type,
            BarTableSessionRecord session,
            String sourceSessionId,
            String targetSessionId,
            String fromTableId,
            String toTableId,
            long minConsumptionBeforeCent,
            long minConsumptionAfterCent,
            Instant renewedUntil,
            long additionalMinConsumptionCent,
            long additionalDepositAmountCent,
            long additionalServiceFeeCent,
            String reason,
            String requestedByUserId,
            boolean approvalRequired,
            String idempotencyKey,
            List<String> evidenceAttachmentIds,
            String snapshotJson
    ) {
        String key = requireText(idempotencyKey, "idempotency_key");
        return new BarTableSessionAdjustmentRecord(
                "adjustment_" + slug(type + ":" + key),
                session.id(),
                type,
                sourceSessionId,
                targetSessionId,
                fromTableId,
                toTableId,
                session.barId(),
                session.merchantId(),
                session.businessDate(),
                minConsumptionBeforeCent,
                minConsumptionAfterCent,
                renewedUntil,
                additionalMinConsumptionCent,
                additionalDepositAmountCent,
                additionalServiceFeeCent,
                reason,
                requestedByUserId,
                approvalRequired,
                "applied",
                key,
                evidenceAttachmentIds,
                snapshotJson,
                Instant.now()
        );
    }

    private String sessionSnapshot(BarTableSessionRecord before, BarTableSessionRecord after) {
        return """
                {"session_id":"%s","from_table_id":"%s","to_table_id":"%s","version_before":%d,"version_after":%d}
                """.formatted(
                jsonText(before.id()),
                jsonText(before.tableId()),
                jsonText(after.tableId()),
                before.sessionVersion(),
                after.sessionVersion()
        ).trim();
    }

}
