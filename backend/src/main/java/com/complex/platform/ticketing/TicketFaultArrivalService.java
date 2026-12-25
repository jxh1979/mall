package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.amusement.AmusementFaultCompensationBatchRecord;
import com.complex.platform.amusement.AmusementFaultCompensationItemRecord;
import com.complex.platform.amusement.AmusementFaultCompensationService;
import com.complex.platform.amusement.AmusementParkWideFaultRecord;
import com.complex.platform.amusement.JdbcAmusementFaultCompensationRepository;
import com.complex.platform.amusement.JdbcAmusementParkWideFaultRepository;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.gate.SensitiveLocationGuard;
import com.complex.platform.gate.TerminalSwitchGuard;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1214 条（ENUM:148「当时尚未核销、对应门票或权益仍在有效期内，并且故障当天本人到场、在手机上完成现场登记的持票客人（登记时系统核对手机定位在综合体范围内）；
 * 没有登记的不延期」；BSM:800「只把原核销权延长到补偿有效期内使用，不增加原次数」）：没入园的客人在全园故障当天到场自己登记，原票延期；
 * 解除当天又入场的取消，以后来用掉一次即收回。
 */
@Service
public class TicketFaultArrivalService {

    static final String CANCELLED = "amusement.fault_compensation.arrival_cancelled";
    private static final AuditedOperation REGISTER = AuditedOperation.of("amusement.fault_compensation.arrival_registered",
            "amusement.fault_compensation.arrival_register_failed", "not_applicable", "ticket_instance");

    /** 一个人份登记后的实际有效期。 */
    public record ExtendedShare(int slotIndex, Instant validTo) {
    }

    public record Registration(String parentTicketId, List<ExtendedShare> shares) {
    }

    /** 该人份本营业日的一次成功核销。 */
    private record Use(boolean ride, Instant at) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final TicketingRepository tickets;
    private final TicketVerificationService verifications;
    private final TicketFaultExtensions extensions;
    private final JdbcAmusementParkWideFaultRepository faults;
    private final JdbcAmusementFaultCompensationRepository compensations;
    private final AmusementFaultCompensationService compensationPolicies;
    private final SensitiveLocationGuard location;
    private final TerminalSwitchGuard terminalSwitch;
    private final BusinessDayResolver businessDays;
    private final AuditedOperationExecutor operations;
    private final AuditEventService auditEvents;

    public TicketFaultArrivalService(NamedParameterJdbcTemplate jdbc, TicketingRepository tickets, TicketVerificationService verifications,
            TicketFaultExtensions extensions, JdbcAmusementParkWideFaultRepository faults,
            JdbcAmusementFaultCompensationRepository compensations, AmusementFaultCompensationService compensationPolicies,
            SensitiveLocationGuard location, TerminalSwitchGuard terminalSwitch, BusinessDayResolver businessDays,
            AuditedOperationExecutor operations, AuditEventService auditEvents) {
        this.jdbc = jdbc;
        this.tickets = tickets;
        this.verifications = verifications;
        this.extensions = extensions;
        this.faults = faults;
        this.compensations = compensations;
        this.compensationPolicies = compensationPolicies;
        this.location = location;
        this.terminalSwitch = terminalSwitch;
        this.businessDays = businessDays;
        this.operations = operations;
        this.auditEvents = auditEvents;
    }

    // ── 到场登记 ─────────────────────────────────────────────────────────────

    /** 把这张父票里本人名下能登记的人份一次登记完；一份都不能登记时按第一条不满足的条件拒绝，这次故障已登记过的原样返回。 */
    @Transactional
    public Registration register(String customerId, String parentTicketId, String idempotencyKey, Double latitude, Double longitude) {
        List<Integer> mine = tickets.listSlotHoldersByHolder(customerId).stream().filter(holder -> holder.parentTicketId().equals(parentTicketId))
                .map(TicketSlotHolderRecord::slotIndex).toList();
        if (mine.isEmpty()) {
            throw ApiException.forbidden("CUSTOMER_ORDER_FORBIDDEN", "该票不属于当前客人");
        }
        String project = projectOf(parentTicketId);
        // PGM:744「前端隐藏只是辅助，后端接口必须独立校验」：终端开关与定位都在幂等之前，被拒不占用提交编号。
        terminalSwitch.checkTerminalEnabledAtProject(project);
        location.requireCustomerInside(project, latitude, longitude);
        Map<String, Object> trail = new LinkedHashMap<>();
        return operations.executeWrite("registerTicketFaultArrival:" + customerId, idempotencyKey, Map.of("parent_ticket_id", parentTicketId),
                Registration.class, REGISTER, () -> registerShares(customerId, parentTicketId, mine, project, trail), saved -> parentTicketId, trail);
    }

    private Registration registerShares(String customerId, String parentTicketId, List<Integer> mine, String project, Map<String, Object> trail) {
        jdbc.queryForList("SELECT id FROM ticket_instances WHERE id = :id FOR UPDATE", Map.of("id", parentTicketId), String.class);
        TicketInstanceRecord parent = tickets.findTicketInstanceById(parentTicketId).orElseThrow();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        AmusementParkWideFaultRecord fault = faultOfToday(project, now);
        List<ExtendedShare> shares = new ArrayList<>();
        String refused = null;
        for (int slot : mine) {
            AmusementFaultCompensationItemRecord item = fault == null ? null
                    : compensations.findItemOfFault(fault.id(), parentTicketId, slot).orElse(null);
            if (item == null || !AmusementFaultCompensationItemRecord.KIND_EXTEND.equals(item.kind()) || "cancelled".equals(item.status())) {
                List<IssuedEntitlementRecord> rights = tickets.listIssuedEntitlementsByParentSlotForUpdate(parentTicketId, slot);
                String obstacle = obstacle(fault, parent, slot, rights, now);
                if (obstacle != null) {
                    refused = refused == null ? obstacle : refused;
                    continue;
                }
                item = extend(fault, customerId, parent, slot, rights, now);
            }
            shares.add(new ExtendedShare(slot, item.newValidTo()));
        }
        if (shares.isEmpty()) {
            throw ApiException.conflict("PARK_FAULT_ARRIVAL_NOT_ELIGIBLE", refused);
        }
        trail.put("fault_id", fault.id());
        trail.put("slot_indexes", shares.stream().map(ExtendedShare::slotIndex).toList());
        return new Registration(parentTicketId, shares);
    }

    /** 该人份此刻不能登记的原因，能登记为空。 */
    private String obstacle(AmusementParkWideFaultRecord fault, TicketInstanceRecord parent, int slot, List<IssuedEntitlementRecord> rights, Instant now) {
        if (fault == null) {
            return "今天没有全园故障";
        }
        if (fault.liftedAt() != null && !parent.createdAt().isBefore(fault.liftedAt())) {
            return "这张票是故障解除后买的";
        }
        List<IssuedEntitlementRecord> rides = usableRides(rights);
        if (!"active".equals(parent.status()) || rides.isEmpty()) {
            return "这张票没有还能用的游乐权益";
        }
        // BSM:807「同票已开启的那个场次一经结束即永无法入场」：同伴早先来过、自己没来的那份已经终结，不能靠登记活过来。
        boolean sessionOver = parent.sameSessionBound() && tickets.findFirstSession(parent.id()).filter(session -> session.endedAt(now)).isPresent()
                && !TicketFaultExtensions.freeOfFirstSession(extensions, parent.id(), slot);
        if (sessionOver || rides.stream().allMatch(ride -> ride.validTo() != null && now.isAfter(ride.validTo())
                && !verifications.ticketCheckedInThisSession(ride, now))) {
            return "这张票已经过期";
        }
        List<Use> today = usesSince(parent.id(), slot, dayStart(fault.projectId(), now));
        if (today.stream().anyMatch(Use::ride)) {
            return "今天已经入园，不用登记";
        }
        if (today.isEmpty()) {
            // BSM:800「场次结束时仍未核销的权益即行终结」：早先来过、检票已用完而今天没来过的，剩下的游乐本来就进不去。
            if (TicketFaultExtensions.checkInUsedUp(rights, now) && extensions.of(parent.id(), slot).isEmpty()) {
                return "这张票没有还能用的游乐权益";
            }
        } else if (fault.liftedAt() != null && !today.getFirst().at().isBefore(fault.liftedAt())) {
            return "故障解除后才到场入场，不再延期";
        }
        return compensations.findItemOfFault(fault.id(), parent.id(), slot).isPresent() ? "这次故障已经补偿过这张票" : null;
    }

    private AmusementFaultCompensationItemRecord extend(AmusementParkWideFaultRecord fault, String customerId, TicketInstanceRecord parent, int slot,
            List<IssuedEntitlementRecord> rights, Instant now) {
        int days = compensationPolicies.resolvePolicy(fault.projectId()).validityDays();
        IssuedEntitlementRecord ride = usableRides(rights).getFirst();
        Instant until = now.plus(days, ChronoUnit.DAYS);
        Instant validTo = ride.validTo() == null || ride.validTo().isAfter(until) ? ride.validTo() : until;
        String batch = compensations.joinArrivalBatch(new AmusementFaultCompensationBatchRecord("afcb_" + UUID.randomUUID().toString().replace("-", ""),
                fault.id(), fault.projectId(), "issued", "全园故障当天到场登记延期", AmusementFaultCompensationService.BEARER_AMUSEMENT_COMPANY, days,
                fault.activatedAt(), fault.liftedAt() == null ? now : fault.liftedAt(), null, null, null, null, null, null, null, 1, 0, now, now,
                AmusementFaultCompensationBatchRecord.EVENT_ARRIVAL_REGISTRATION, null, null));
        AmusementFaultCompensationItemRecord item = new AmusementFaultCompensationItemRecord("afci_" + UUID.randomUUID().toString().replace("-", ""),
                batch, fault.id(), fault.projectId(), ride.id(), ride.orderId(), ride.ticketTypeId(), parent.id(), slot, customerId,
                AmusementFaultCompensationItemRecord.KIND_EXTEND, 1, null, null, ride.validTo(), "issued", validTo, List.of(), null, null, null, now, now, null);
        compensations.insertItem(item);
        // 今天已进楼或进过酒吧的，酒吧与酒水当晚照用，只延没用的游乐；今天没用过的整份延，检票已用完的（上次故障延过、早先来过）仍只延游乐。
        boolean wholeShare = usesSince(parent.id(), slot, dayStart(fault.projectId(), now)).isEmpty() && !TicketFaultExtensions.checkInUsedUp(rights, now);
        jdbc.update("UPDATE issued_entitlements SET valid_to = GREATEST(valid_to, :until), updated_at = :now" + ORIGINAL_RIGHTS
                + " AND status = 'active' AND used_times < total_times" + (wholeShare ? "" : " AND " + RIDE),
                share(parent.id(), slot).addValue("until", at(until)).addValue("now", at(now)));
        return item;
    }

    // ── 核销之后：取消、部分恢复、用掉收回 ──────────────────────────────────────

    /**
     * 与核销同一事务。故障没解除或今天解除：解除后才入场的取消资格（BSM:801「故障解除后才原入场的，取消该事件下的补偿资格」），其余只让酒吧、酒水恢复原有效期；
     * 以后的日子：单次票来用一次就只剩当晚，原有效期还没到也一样（ENUM:148「原票为单次的，该次仍只可核销一次」），多次票在原有效期内照原票用。
     */
    @EventListener
    public void used(TicketRewardFacts.Used event) {
        VerificationRecord verification = tickets.findVerificationById(event.verificationId()).orElseThrow();
        IssuedEntitlementRecord entitlement = tickets.findIssuedEntitlementById(verification.entitlementId()).orElseThrow();
        String parent = entitlement.parentTicketId();
        int slot = entitlement.slotIndex();
        List<AmusementFaultCompensationItemRecord> open = parent == null ? List.of() : openExtensions(parent, slot);
        if (open.isEmpty()) {
            return;
        }
        AmusementFaultCompensationItemRecord latest = open.getFirst();
        String project = latest.projectId();
        Instant now = verification.createdAt();
        Instant today = dayStart(project, now);
        AmusementParkWideFaultRecord fault = faults.findById(latest.faultId()).orElseThrow();
        if (fault.liftedAt() == null || !fault.liftedAt().isBefore(today)) {
            boolean lateArrival = fault.liftedAt() != null && (isRide(entitlement)
                    || usesSince(parent, slot, today).stream().noneMatch(use -> use.at().isBefore(fault.liftedAt())));
            capValidity(project, parent, slot, latest.originalValidTo(), now, lateArrival);
            if (lateArrival) {
                compensations.cancelExtension(latest.id(), now);
                auditEvents.recordSuccess(CANCELLED, "not_applicable", "ticket_instance", parent, null, null,
                        Map.of("fault_id", fault.id(), "slot_indexes", List.of(slot), "verification_id", verification.id()));
            }
            return;
        }
        Instant original = open.getLast().originalValidTo();
        int visits = tickets.maxEntryTotalTimes(parent, slot);
        if (visits == 0) {
            visits = tickets.listIssuedEntitlementsByParentSlot(parent, slot).stream().filter(right -> right.compensationItemId() == null && isRide(right))
                    .mapToInt(IssuedEntitlementRecord::totalTimes).max().orElse(1);
        }
        if (visits > 1 && original != null && !now.isAfter(original)) {
            return;
        }
        capValidity(project, parent, slot, now, now, true);
        open.forEach(item -> compensations.markItemFulfilled(item.id(), verification.id(), now, null));
    }

    /**
     * 延长的有效期收回到 until（取消的收回到原有效期，来用掉的收到此刻）；until 早于今晚闭店的取闭店：人正在场，没用完的当晚照用、闭店后才归集。
     * 取闭店时刻、不取营业日结束时刻：月末那天没用掉的钱不能记进下个月。只缩短不延长；rides＝游乐行要不要一起收。
     */
    private void capValidity(String project, String parentTicketId, int slot, Instant until, Instant now, boolean rides) {
        Instant close = businessDays.closeAt(project, null, businessDays.businessDate(project, null, now)).toInstant();
        Instant limit = until == null || until.isAfter(close) ? until : close;
        jdbc.update("UPDATE issued_entitlements SET valid_to = LEAST(valid_to, :limit), updated_at = :now" + ORIGINAL_RIGHTS
                + (rides ? "" : " AND NOT " + RIDE), share(parentTicketId, slot).addValue("limit", limit == null ? null : at(limit)).addValue("now", at(now)));
    }

    // ── 我的票 ──────────────────────────────────────────────────────────────

    /** 我的票每行标「延期」，并标出此刻能到场登记的游乐行；今天没有全园故障的综合体不逐份查。 */
    List<CustomerTicketResponse> mark(List<CustomerTicketResponse> rows) {
        Instant now = Instant.now();
        Map<String, Optional<AmusementParkWideFaultRecord>> faultByProject = new HashMap<>();
        Map<String, Instant> extendedTo = new HashMap<>();
        Map<String, Boolean> registrable = new HashMap<>();
        return rows.stream().map(row -> {
            if (row.parentTicketId() == null || row.compensationKind() != null) {
                return row;
            }
            String share = row.parentTicketId() + "#" + row.slotIndex();
            if (!registrable.containsKey(share)) {
                openExtensions(row.parentTicketId(), row.slotIndex()).stream().findFirst().ifPresent(item -> extendedTo.put(share, item.newValidTo()));
                String project = projectOf(row.parentTicketId());
                AmusementParkWideFaultRecord fault = faultByProject.computeIfAbsent(String.valueOf(project),
                        key -> Optional.ofNullable(faultOfToday(project, now))).orElse(null);
                registrable.put(share, fault != null && obstacle(fault, tickets.findTicketInstanceById(row.parentTicketId()).orElseThrow(), row.slotIndex(),
                        tickets.listIssuedEntitlementsByParentSlot(row.parentTicketId(), row.slotIndex()), now) == null);
            }
            return row.withFaultExtension(row.validTo() != null && row.validTo().equals(extendedTo.get(share)),
                    registrable.get(share) && row.remainingTimes() > 0 && isRide(row.entitlementType()));
        }).toList();
    }

    // ── 取数 ────────────────────────────────────────────────────────────────

    private static final String ORIGINAL_RIGHTS = " WHERE parent_ticket_id = :parent AND slot_index = :slot AND compensation_item_id IS NULL AND valid_to IS NOT NULL";
    private static final String RIDE = "LOWER(entitlement_type) LIKE 'amusement%'";

    /** 该人份登记了、还没用掉也没取消的延期，最近登记的在前。 */
    private List<AmusementFaultCompensationItemRecord> openExtensions(String parentTicketId, int slot) {
        return extensions.of(parentTicketId, slot).stream().filter(item -> "issued".equals(item.status())).toList();
    }

    /** 本营业日内生效过的全园故障：还没解除（待解除仍算故障中），或今天才解除；同一天几起取最近生效的。 */
    private AmusementParkWideFaultRecord faultOfToday(String project, Instant now) {
        if (project == null) {
            return null;
        }
        Instant today = dayStart(project, now);
        return faults.list(project, null).stream()
                .filter(fault -> fault.activatedAt() != null && (fault.liftedAt() == null || !fault.liftedAt().isBefore(today)))
                .max(Comparator.comparing(AmusementParkWideFaultRecord::activatedAt)).orElse(null);
    }

    private Instant dayStart(String project, Instant now) {
        return businessDays.start(project, null, businessDays.businessDate(project, null, now));
    }

    private String projectOf(String parentTicketId) {
        return tickets.findTicketInstanceById(parentTicketId).map(TicketInstanceRecord::orderId).flatMap(tickets::findTicketOrderById)
                .map(TicketOrderRecord::projectId).orElse(null);
    }

    private List<Use> usesSince(String parentTicketId, int slot, Instant since) {
        return jdbc.query("""
                SELECT LOWER(e.entitlement_type) LIKE 'amusement%' AS ride, v.created_at
                  FROM ticket_verifications v JOIN issued_entitlements e ON e.id = v.entitlement_id
                 WHERE e.parent_ticket_id = :parent AND e.slot_index = :slot AND v.status = 'success' AND v.created_at >= :since
                 ORDER BY v.created_at
                """, share(parentTicketId, slot).addValue("since", at(since)),
                (rs, n) -> new Use(rs.getBoolean("ride"), rs.getTimestamp("created_at").toInstant()));
    }

    private static List<IssuedEntitlementRecord> usableRides(List<IssuedEntitlementRecord> rights) {
        return rights.stream().filter(right -> right.compensationItemId() == null && isRide(right) && "active".equals(right.status())
                && right.remainingTimes() > 0).toList();
    }

    static boolean isRide(IssuedEntitlementRecord right) {
        return isRide(right.entitlementType());
    }

    private static boolean isRide(String entitlementType) {
        return entitlementType != null && entitlementType.toLowerCase(java.util.Locale.ROOT).startsWith("amusement");
    }

    private static MapSqlParameterSource share(String parentTicketId, int slot) {
        return new MapSqlParameterSource("parent", parentTicketId).addValue("slot", slot);
    }

    private static java.time.OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
