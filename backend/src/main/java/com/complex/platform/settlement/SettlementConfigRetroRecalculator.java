package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.access.AccessActor;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R2（BSM:521「经最高权限审批后才可执行，追溯的范围与影响金额逐笔留痕。」；第十八批裁决 82「申请时系统按新版本逐笔重算、
 * 列出逐笔影响金额；最高权限批准后……自动补记调整、多退少补；原单锁定版本不改」）：一类涉钱配置一个重算器。由 {@link SettlementConfigRetroService#run}
 * 在全局执行锁之后调用——提交时包在保存点里预览、取到结果即回滚，执行时同一段代码落库（已-12、已-13）。
 */
public interface SettlementConfigRetroRecalculator {

    /** 结算配置中心的配置组码（与转正泛化的 configType 同词）。 */
    String configType();

    /** 同一配置类型多个重算器时按配置行认领（不看 status，等批期间被换掉也认得出）。 */
    default boolean owns(String configId) {
        return true;
    }

    /** 费种中文名，只许六个：支付通路费、第三方平台佣金、门票综合服务费、赠送权益预估成本、内部结算价、卡座提成费率（追-66）。 */
    String feeLabel();

    /** 曾经生效过的版本（非草案、status 为 active 或 inactive、填了生效起始日期），新到旧（追-32、追-31、已-1）。 */
    List<RetroVersion> versions();

    /** 同一口径取一个版本；不在口径内返回 null（追-1、已-3）。 */
    RetroVersion version(String configId);

    /** 范围内按该版本应适用的单据，含影响为 0 的；在锁后调，可锁行；读现行数不用数据库 now()（E1-R2 一）。 */
    List<RetroDocument> documents(RetroScope scope);

    /** 未标最终的行（「营业日 · 单位 · 类别」），空＝都标了；不抛（E1-R4 ①）。 */
    List<String> nonFinalDays(RetroScope scope, List<RetroDocument> docs);

    /** 提交就不许的原因（中文句子），空＝放行。 */
    default List<String> submitBlockers(RetroScope scope, List<RetroDocument> docs) {
        return List.of();
    }

    /** 批准、执行、补分时拦的原因（中文句子），空＝放行；执行月与 {@link RetroExecution#executionMonth()} 同一算法（追-50）。 */
    default List<String> executeBlockers(RetroScope scope, List<RetroDocument> docs, YearMonth executionMonth) {
        return List.of();
    }

    /** 通票池类：本次各池快照将增加的扣项（父票编号 → 分，只给正数）。 */
    default Map<String, Long> poolIncreases(RetroScope scope, List<RetroDocument> docs) {
        return Map.of();
    }

    /** 通票池类的费种组件（route_fee、sales_fee、gift_cost、service_fee），其余为空。 */
    default String poolComponent() {
        return null;
    }

    /** 只有通路费层、佣金层要等对方结清（追-94）。 */
    default boolean needsCounterpartySettlement() {
        return false;
    }

    /** 只有卡座提成不走付账日规则（到期取下一个付账日，已-10）。 */
    default boolean usesPayDayRules() {
        return true;
    }

    /** 差 0 也要 apply（服务费，追-109）。 */
    default boolean keepsUnchanged() {
        return false;
    }

    /** 写这一笔的差额，返回调整记录编号。 */
    String apply(RetroExecution exec, RetroDocument doc);

    /** 全部单据写完后一次（按店合并挂账、各家汇总）。 */
    default void afterApply(RetroExecution exec, List<RetroDocument> docs) {
    }

    /** 明细里后来冲回的单（单据编号 → 已冲回额、已退票未发生补退额、补一句；追-17）。 */
    default Map<String, RetroReversed> reversed(String applicationId) {
        return Map.of();
    }

    /** 已执行状态后面那句去向，含括号（追-65）。 */
    default String settledNote(String applicationId, LocalDate executedOn) {
        return "";
    }

    /** 另列的中文句子（追-155）。 */
    default List<String> notes(RetroScope scope, List<RetroDocument> docs) {
        return List.of();
    }

    /** 范围闸之后的可见判定（内部结算价按现行价目可见口径）。 */
    default boolean visibleTo(AccessActor actor, RetroVersion version) {
        return true;
    }

    /** 给商户的短信正文，空＝用通用写法（E1-R15）。 */
    default String merchantNotice(String applicationId, String merchantId) {
        return null;
    }

    /** 给商户短信的异议截止，空＝按「追溯补退」规则推算（服务费冲小取原账单的，追-122）。 */
    default LocalDate merchantObjectionDeadline(String applicationId, String merchantId) {
        return null;
    }

    /** 给员工的系统通知正文，空＝用通用写法（E1-R15）。 */
    default String employeeNotice(String applicationId, String userId) {
        return null;
    }

    /** 逐笔「调整记录去向」中文（单据编号 → 句子）；不在里面的按调整记录编号译。 */
    default Map<String, String> destinations(String applicationId) {
        return Map.of();
    }

    /** 可申请的版本：summary 店名、综合体名、百分比等中文说明；valueLabel「0.38%」「8%」这类短写；replaced＝现已停用（追-1）。 */
    record RetroVersion(String configType, String configId, String summary, LocalDate effectiveFrom, Instant activatedAt,
                        String projectId, String merchantId, boolean replaced, String valueLabel) {
    }

    /** 追溯范围：营业日 [from, to]，单据时刻早于 before（为空不另限），只收 projectIds 里的综合体（追-34、追-35）。 */
    record RetroScope(String applicationId, RetroVersion version, LocalDate from, LocalDate to, Instant before, Set<String> projectIds) {
        public RetroScope {
            projectIds = projectIds == null ? Set.of() : Set.copyOf(projectIds);
        }

        public boolean covers(LocalDate day, Instant at) {
            return !day.isBefore(from) && !day.isAfter(to) && (before == null || at == null || at.isBefore(before));
        }

        public boolean coversProject(String projectId) {
            return projectId != null && projectIds.contains(projectId);
        }
    }

    /**
     * 范围内一笔单据。current＝现在实际有效的金额（含此前已执行的追溯），影响＝retro − current（正＝少补，负＝多退）。selfOnly＝自收、不产生补退；
     * collectedByOthers＝钱不是娱乐平台公司收的（游乐、传媒自己收款的票，与酒吧、别的公司收的门票以外收款为真）。days 为空时按 (closeScope, businessDate) 落一行。
     */
    record RetroDocument(String documentType, String documentId, String documentLabel, LocalDate businessDate, String projectId,
                         String merchantId, String payeeUserId, String closeScopeType, String closeScopeId, String originalConfigId,
                         String originalLabel, long currentAmountCent, long retroAmountCent, Long originalFeeCent, Long retroFeeCent,
                         boolean selfOnly, boolean collectedByOthers, List<RetroDay> days) {
        public RetroDocument {
            days = days == null ? List.of() : List.copyOf(days);
        }

        public long impactCent() {
            return retroAmountCent - currentAmountCent;
        }
    }

    /** 日结关联的一行（追-27）。 */
    record RetroDay(String scopeType, String scopeId, LocalDate day, long signedCent) {
    }

    /**
     * 一轮执行的上下文：executionDay／executionMonth＝申请第一个综合体在 executedAt 的营业日与其月；round 1 起；counterparty 为空＝不需要对方结清
     * 或提交预览；targets＝本轮逐单累计目标影响（RetroCounterpartyAllocation），priorTargetCent＝本申请此前各轮目标之和（E1-R21）。
     */
    record RetroExecution(String applicationId, RetroScope scope, String feeLabel, Instant executedAt, boolean preview,
                          LocalDate executionDay, String executionMonth, int round, CounterpartySettled counterparty,
                          Map<String, Long> targets, long priorTargetCent, RetroParties parties) {
    }

    /** 对方结清登记累计（两个方向）与是否「对方已按此费率结过」。 */
    record CounterpartySettled(long refundedCum, long paidCum, boolean alreadyAtRate) {
    }

    /** 已冲回额、已退票未发生补退额、补一句（追-17）。 */
    record RetroReversed(long reversedCent, long neverPostedCent, String note) {
    }

    /** 各家各公司汇总（追-45）：正进 pay、负进 collect，不相抵。 */
    final class RetroParties {
        private final Map<List<String>, long[]> rows = new LinkedHashMap<>();

        public void add(String bucket, String partyType, String partyId, String moneyKind, long signedCent) {
            if (signedCent == 0L) {
                return;
            }
            long[] sums = rows.computeIfAbsent(List.of(bucket, partyType, partyId == null ? "" : partyId, moneyKind), k -> new long[2]);
            sums[signedCent > 0 ? 0 : 1] += Math.abs(signedCent);
        }

        /** (bucket, party_type, party_id, money_kind) → {pay, collect}。 */
        public Map<List<String>, long[]> rows() {
            return rows;
        }
    }
}
