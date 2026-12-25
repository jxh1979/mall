package com.complex.platform.ticketing;

// 文件版本：V0.02

import com.complex.platform.amusement.AmusementFaultCompensationItemRecord;
import com.complex.platform.amusement.AmusementParkWideFaultRecord;
import com.complex.platform.amusement.JdbcAmusementFaultCompensationRepository;
import com.complex.platform.amusement.JdbcAmusementParkWideFaultRepository;
import com.complex.platform.common.BusinessDayResolver;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 第 1238 条（BSM:800「上述按对应规则办理的延期或补偿，不受本条场次终结的限制」；ENUM:148「家庭票、多人票按原票的人数与次数规则执行」）：全园故障到场登记的
 * 延期（第 1214 条）怎么影响核销与到期，只读。核销、我的票、到期提醒、转赠、退票与到期归集共用，免得各处判法不一。
 * 各处按可空字段注入，没有注入（内存单测）时照旧判。
 */
@Component
public class TicketFaultExtensions {

    private final JdbcAmusementFaultCompensationRepository compensations;
    private final JdbcAmusementParkWideFaultRepository faults;
    private final TicketingRepository tickets;
    private final BusinessDayResolver businessDays;

    public TicketFaultExtensions(JdbcAmusementFaultCompensationRepository compensations, JdbcAmusementParkWideFaultRepository faults,
            TicketingRepository tickets, BusinessDayResolver businessDays) {
        this.compensations = compensations;
        this.faults = faults;
        this.tickets = tickets;
        this.businessDays = businessDays;
    }

    /** 该人份没被取消的延期记录，最近登记的在前。 */
    List<AmusementFaultCompensationItemRecord> of(String parentTicketId, int slotIndex) {
        return compensations.listExtensions(parentTicketId, slotIndex);
    }

    /**
     * 这一行能不能不受同票首场次约束：补偿补发行一律能，原票行看该人份有没有办过延期。酒吧、酒水只在该人份头一回来用的那个营业日放过：
     * 来过一晚，没用的就随那一场终结（BSM:800「场次结束时仍未核销的权益即行终结」），换天能用的只有延期的游乐。
     */
    static boolean freeOfFirstSession(TicketFaultExtensions extensions, IssuedEntitlementRecord entitlement) {
        return entitlement.compensationItemId() != null
                || freeOfFirstSession(extensions, entitlement.parentTicketId(), entitlement.slotIndex())
                && (TicketFaultArrivalService.isRide(entitlement) || !extensions.cameBeforeToday(entitlement.parentTicketId(), entitlement.slotIndex()));
    }

    /**
     * 第 1239 条：入过场之后，这一行是不是只能在同票首场次用（BSM:800「只能在完成检票环节所在的那一个场次内核销」；ENUM:46「完成检票环节后不得再用于开启另一个
     * 场次」）。多人票、同伴已开场的凑票一律是；单人票看该人份是不是单次票，多次票剩余次数跨场次保留（BSM:780），只含游乐的票按营业日、不算。
     */
    static boolean boundToFirstSession(TicketFaultExtensions extensions, TicketingRepository tickets, TicketInstanceRecord parent,
            IssuedEntitlementRecord entitlement) {
        return (parent.sameSessionBound() || entitlement.compensationItemId() == null
                && tickets.maxEntryTotalTimes(parent.id(), entitlement.slotIndex()) == 1)
                && !freeOfFirstSession(extensions, entitlement);
    }

    private boolean cameBeforeToday(String parentTicketId, int slotIndex) {
        String project = of(parentTicketId, slotIndex).getFirst().projectId();
        return compensations.usedBefore(parentTicketId, slotIndex,
                businessDays.start(project, null, businessDays.businessDate(project, null, Instant.now())));
    }

    /** 只放过登记那个营业日、故障跨夜的到解除那个营业日（第 1259 条）及以前开过的那一场；之后新开的场次，同票各人照旧同一场次。 */
    static boolean freeOfFirstSession(TicketFaultExtensions extensions, String parentTicketId, int slotIndex) {
        if (extensions == null) {
            return false;
        }
        List<AmusementFaultCompensationItemRecord> extended = extensions.of(parentTicketId, slotIndex);
        return !extended.isEmpty() && extensions.tickets.findFirstSession(parentTicketId).filter(session -> extendedAfter(
                extensions.affectedUntil(extended.getFirst()), session.end(), extended.getFirst().projectId(), extensions.businessDays)).isPresent();
    }

    /** 登记与故障解除（还没解除取此刻）两者较晚的：解除前来过的都仍算受故障影响（BSM:801「故障解除后才原入场的，取消该事件下的补偿资格」）。 */
    private Instant affectedUntil(AmusementFaultCompensationItemRecord extended) {
        Instant lifted = faults.findById(extended.faultId()).map(AmusementParkWideFaultRecord::liftedAt).orElseGet(Instant::now);
        return lifted.isAfter(extended.createdAt()) ? lifted : extended.createdAt();
    }

    /** 同上，到期归集取数时已带回这一时刻，直接比。比营业日结束时刻、不比闭店时刻：酒吧可能比综合体闭店更晚。 */
    public static boolean extendedAfter(Instant affectedUntil, Instant firstSessionEnd, String projectId, BusinessDayResolver businessDays) {
        return affectedUntil != null && (firstSessionEnd == null
                || !firstSessionEnd.isAfter(businessDays.end(projectId, null, businessDays.businessDate(projectId, null, affectedUntil))));
    }

    /** 延期的游乐不用再检票：检票类权益故障当晚已用掉或已过期，延期不另送一次入场。补偿补发的是完整票面，照旧先检票。 */
    boolean skipsCheckIn(IssuedEntitlementRecord entitlement, Instant now) {
        return entitlement.compensationItemId() == null && !of(entitlement.parentTicketId(), entitlement.slotIndex()).isEmpty()
                && checkInUsedUp(tickets.listIssuedEntitlementsByParentSlot(entitlement.parentTicketId(), entitlement.slotIndex()), now);
    }

    /** 该人份有检票类权益（补偿补发的不算）、此刻却一条都不能核。通票里大楼和每家酒吧各有一条，单次票来过一次，剩下的就随那一场终结，也算用完。 */
    static boolean checkInUsedUp(List<IssuedEntitlementRecord> slotRights, Instant now) {
        List<IssuedEntitlementRecord> checkIns = slotRights.stream()
                .filter(e -> e.compensationItemId() == null && List.of("ticket", "entry", "admission").contains(e.entitlementType())).toList();
        boolean singleVisitDone = checkIns.stream().allMatch(e -> e.totalTimes() <= 1) && checkIns.stream().anyMatch(e -> e.usedTimes() > 0);
        return !checkIns.isEmpty() && (singleVisitDone || checkIns.stream().noneMatch(e -> "active".equals(e.status()) && e.remainingTimes() > 0
                && (e.validTo() == null || !now.isAfter(e.validTo()))));
    }
}
