package com.complex.platform.settlement;

// 文件版本：V0.03

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.CounterpartyRow;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.DayRow;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.EventRow;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.ItemRow;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.PartyRow;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.RetroHead;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroParties;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroReversed;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroScope;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroVersion;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R6（追-1、追-5、追-8、追-11、追-12、追-17、追-22、追-33、追-36、追-45、追-65、已-12、已-13、已-15；2026-12-02 E1-Q1、
 * E1-Q2、E1-Q2a）：申请页与审批页看得到的全部内容（只读）——逐笔、按原来各版分列、每家每公司、批时与执行时两个数和变动、封账分红跨年月份、未结异议、
 * 该版已被替换、冲回后的净额、对方结清两个方向、受影响的日结（E1-R16）。全中文，不露编号（已-15）。
 */
@Component
public class RetroApplicationViews {

    private final JdbcSettlementConfigRetroRepository repository;
    private final RetroScopes scopes;
    private final JdbcTemplate jdbc;
    private final PiiCipher pii;
    private final BusinessDayResolver businessDays;

    public RetroApplicationViews(JdbcSettlementConfigRetroRepository repository, RetroScopes scopes, JdbcTemplate jdbc,
                                 BusinessDayResolver businessDays, PiiCipher pii) {
        this.pii = pii;
        this.repository = repository;
        this.scopes = scopes;
        this.jdbc = jdbc;
        this.businessDays = businessDays;
    }

    /** 申请页：可申请的版本与最近的申请（不带明细）。 */
    public record RetroOverview(List<RetroVersion> versions, List<RetroApplication> applications) {
    }

    /** 追溯申请：列表只带头与合计，详情另带时间线、两份汇总、变动、按原版、各家、月份、逐笔分页、对方结清、日结、提示。 */
    public record RetroApplication(String id, String configType, String configId, String feeLabel, String versionLabel,
                                   boolean versionReplaced, LocalDate retroFrom, LocalDate retroTo, Instant retroBefore, String rangeText,
                                   boolean allProjects, List<String> projectIds, String projectNames, String reasonCategory,
                                   String reasonCategoryLabel, String reason, List<String> evidenceAttachmentIds, String status,
                                   String statusLabel, String reviewId, long submittedImpactCent, int submittedItemCount,
                                   int submittedUnaffectedCount, Long executedImpactCent, Integer executedItemCount,
                                   Integer executedUnaffectedCount, Long reversedCent, Long neverPostedCent, Long netImpactCent,
                                   String submittedBy, String submittedByName, Instant submittedAt, Instant decidedAt, Instant executedAt,
                                   Instant remainderClosedAt, List<RetroEvent> events, RetroSummary submittedSummary,
                                   RetroSummary executedSummary, List<RetroChange> changes, List<RetroOriginalGroup> byOriginal,
                                   List<RetroParty> parties, List<RetroMonth> months, List<RetroItem> items, Integer itemsTotal,
                                   Integer page, Integer size, String unaffectedNote, RetroCounterparty counterparty, List<String> notes,
                                   List<String> hints, List<RetroDailyClose> dailyCloses, List<RetroIncentive> incentives) {
    }

    /** 与这份追溯五项全同的已批追溯激励（E1-R6 incentive 一节、E1-R20 五）：张数、娱乐平台公司要多贴的合计、批准人与时间。 */
    public record RetroIncentive(String id, int ticketCount, long subsidyCent, String decidedBy, String decidedByName, Instant decidedAt) {
    }

    public record RetroEvent(String event, String eventLabel, String actorId, String actorName, String note, Long impactCent,
                             Integer itemCount, Instant createdAt) {
    }

    public record RetroSummary(int itemCount, long impactCent, int unaffectedCount, long payCent, long collectCent) {
    }

    public record RetroChange(String documentType, String documentId, String documentLabel, String change, String text,
                              Long submittedImpactCent, Long executedImpactCent) {
    }

    public record RetroOriginalGroup(String originalLabel, int itemCount, long payCent, long collectCent) {
    }

    public record RetroParty(String bucket, String bucketLabel, String partyType, String partyId, String partyName, String moneyKind,
                             String moneyKindLabel, long payCent, long collectCent, boolean hasOpenDispute) {
    }

    public record RetroMonth(String month, String monthLabel, boolean closed, boolean dividend, boolean crossYear) {
    }

    public record RetroItem(String documentType, String documentId, String documentLabel, LocalDate businessDate, String originalConfigId,
                            String originalLabel, long originalAmountCent, long retroAmountCent, long impactCent, String impactLabel,
                            Long originalFeeCent, Long retroFeeCent, boolean selfOnly, String adjustmentRef, String destination,
                            long reversedCent, long neverPostedCent, String reversedNote) {
    }

    public record RetroCounterparty(List<RetroCounterpartyDirection> directions, List<RetroCounterpartySettlement> settlements) {
    }

    public record RetroCounterpartyDirection(String direction, String directionLabel, long systemCent, long registeredCent,
                                             long allocatedCent, long remainingCent, long overCent, boolean closed, String text) {
    }

    public record RetroCounterpartySettlement(String id, boolean alreadyAtRate, long refundedCent, long paidCent, LocalDate settledOn,
                                              List<String> evidenceAttachmentIds, String note, String registeredBy,
                                              String registeredByName, Instant registeredAt) {
    }

    public record RetroDailyClose(String dailyCloseId, String scopeType, String scopeId, String scopeName, LocalDate businessDate,
                                  int docCount, long payCent, long collectCent, String text) {
    }

    /** 列表一行：只带头与合计。 */
    public RetroApplication row(RetroHead h) {
        RetroText text = new RetroText(jdbc, pii);
        RetroVersion version = version(h);
        return new RetroApplication(h.id(), h.configType(), h.configId(), h.feeLabel(), h.versionLabel(), version != null && version.replaced(),
                h.retroFrom(), h.retroTo(), h.retroBefore(), range(h, version), h.allProjects(), h.projectIds(), text.projects(h.projectIds()),
                h.reasonCategory(), RetroText.REASON_LABELS.get(h.reasonCategory()), h.reason(), h.evidenceAttachmentIds(), h.status(),
                statusLabel(h), h.reviewId(), h.submittedImpactCent(), h.submittedItemCount(), h.submittedUnaffectedCount(),
                h.executedImpactCent(), h.executedItemCount(), h.executedUnaffectedCount(), null, null, null, h.submittedBy(),
                text.person(h.submittedBy()), h.submittedAt(), h.decidedAt(), h.executedAt(), h.remainderClosedAt(), null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    /** 详情（逐笔分页，page 从 1 起、默认 50 条）。 */
    public RetroApplication detail(RetroHead h, Integer page, Integer size, List<String> hints) {
        RetroText text = new RetroText(jdbc, pii);
        RetroVersion version = version(h);
        SettlementConfigRetroRecalculator r = scopes.recalculator(h.configType(), h.configId());
        boolean executed = h.executedAt() != null;
        List<ItemRow> submitted = repository.items(h.id(), "submitted");
        List<ItemRow> executedItems = repository.items(h.id(), "executed");
        List<ItemRow> current = executed ? executedItems : submitted;
        List<PartyRow> submittedParties = repository.parties(h.id(), "submitted");
        List<PartyRow> executedParties = repository.parties(h.id(), "executed");
        Map<String, RetroReversed> reversed = executed ? r.reversed(h.id()) : Map.of();
        Map<String, String> destinations = executed ? r.destinations(h.id()) : Map.of();
        long reversedCent = reversed.values().stream().mapToLong(RetroReversed::reversedCent).sum();
        long neverPosted = reversed.values().stream().mapToLong(RetroReversed::neverPostedCent).sum();
        int pageNo = page == null || page < 1 ? 1 : page;
        int pageSize = size == null || size < 1 ? 50 : Math.min(size, 200);
        List<ItemRow> affected = current.stream().filter(i -> i.impactCent() != 0L).toList();
        List<RetroItem> items = affected.stream().skip((long) (pageNo - 1) * pageSize).limit(pageSize).map(i -> {
            RetroReversed rv = reversed.get(i.documentId());
            String destination = destinations.containsKey(i.documentId()) ? destinations.get(i.documentId()) : RetroText.ofRef(i.adjustmentRef());
            return new RetroItem(i.documentType(), i.documentId(), i.documentLabel(), i.businessDate(), i.originalConfigId(), i.originalLabel(),
                    i.originalAmountCent(), i.retroAmountCent(), i.impactCent(), i.selfOnly() ? "自收，不产生补退" : RetroText.impact(i.impactCent()),
                    i.originalFeeCent(), i.retroFeeCent(), i.selfOnly(), i.adjustmentRef(), destination, rv == null ? 0L : rv.reversedCent(),
                    rv == null ? 0L : rv.neverPostedCent(), reversedNote(rv));
        }).toList();
        int unaffected = current.size() - affected.size();
        List<RetroEvent> events = repository.events(h.id()).stream().map(e -> new RetroEvent(e.event(),
                RetroText.EVENT_LABELS.get(e.event()), e.actorId(), text.person(e.actorId()), e.note(), e.impactCent(), e.itemCount(),
                e.createdAt())).toList();
        RetroScope scope = new RetroScope(h.id(), version, h.retroFrom(), h.retroTo(), h.retroBefore(), Set.copyOf(h.projectIds()));
        return new RetroApplication(h.id(), h.configType(), h.configId(), h.feeLabel(), h.versionLabel(), version != null && version.replaced(),
                h.retroFrom(), h.retroTo(), h.retroBefore(), range(h, version), h.allProjects(), h.projectIds(), text.projects(h.projectIds()),
                h.reasonCategory(), RetroText.REASON_LABELS.get(h.reasonCategory()), h.reason(), h.evidenceAttachmentIds(), h.status(),
                statusLabel(h), h.reviewId(), h.submittedImpactCent(), h.submittedItemCount(), h.submittedUnaffectedCount(),
                h.executedImpactCent(), h.executedItemCount(), h.executedUnaffectedCount(), executed ? reversedCent : null,
                executed ? neverPosted : null, executed ? h.executedImpactCent() - reversedCent - neverPosted : null, h.submittedBy(),
                text.person(h.submittedBy()), h.submittedAt(), h.decidedAt(), h.executedAt(), h.remainderClosedAt(), events,
                summary(h.submittedItemCount(), h.submittedImpactCent(), h.submittedUnaffectedCount(), submittedParties),
                executed ? summary(h.executedItemCount(), h.executedImpactCent(), h.executedUnaffectedCount(), executedParties) : null,
                executed ? changes(submitted, executedItems) : List.of(), byOriginal(affected),
                parties(executed ? executedParties : submittedParties, text), months(h, current), items, affected.size(), pageNo, pageSize,
                unaffected > 0 ? "另有 " + unaffected + " 笔算出来没差，不逐笔列" : null,
                RetroGates.awaitsCounterparty(r, current, ItemRow::impactCent, ItemRow::collectedByOthers) || !repository.counterparty(h.id()).isEmpty()
                        ? counterparty(h, current, text) : null, version == null ? List.of() : r.notes(scope, List.of()),
                hints, dailyCloses(h.id(), text), incentives(h).stream().map(i -> new RetroIncentive(i.id(), i.ticketCount(), i.subsidyCent(),
                        i.decidedBy(), text.person(i.decidedBy()), i.decidedAt())).toList());
    }

    /** 与这份追溯五项全同（费种、版本、起止日、勾选综合体）的已批追溯激励，按批准先后。 */
    List<RetroIncentive> incentives(RetroHead h) {
        List<String> projects = JdbcSettlementConfigRetroRepository.sortedProjects(h.projectIds());
        return jdbc.query("""
                SELECT id, ticket_count, subsidy_cent, decided_by, decided_at, project_ids FROM pass_retro_incentive_applications
                 WHERE status = 'approved' AND config_type = ? AND config_id = ? AND retro_from = ? AND retro_to = ?
                 ORDER BY decided_at, id
                """, (rs, i) -> JdbcSettlementConfigRetroRepository.sortedProjects(List.of((String[]) rs.getArray(6).getArray())).equals(projects)
                        ? new RetroIncentive(rs.getString(1), rs.getInt(2), rs.getLong(3), rs.getString(4), null, rs.getTimestamp(5).toInstant())
                        : null, h.configType(), h.configId(), h.retroFrom(), h.retroTo())
                .stream().filter(java.util.Objects::nonNull).toList();
    }

    /** 还差对方补来的合计（两个方向），「不执行了」用。 */
    long remaining(RetroHead h) {
        RetroCounterparty cp = counterparty(h, repository.items(h.id(), "executed"), new RetroText(jdbc, pii));
        return cp.directions().stream().mapToLong(RetroCounterpartyDirection::remainingCent).sum();
    }

    /** 送审快照文本（全中文，已-15、追-12）：「补」「退」取各家汇总的 pay、collect 合计，不按影响正负拆；门票以外收款的手续费各收款方自己担，不算补退，另写一句（1113-R2）。 */
    String snapshot(RetroHead h, RetroVersion version, List<RetroDocument> docs, RetroParties parties, List<String> notes) {
        long pay = 0L;
        long collect = 0L;
        long ownLess = 0L;
        long ownMore = 0L;
        for (Map.Entry<List<String>, long[]> row : parties.rows().entrySet()) {
            boolean own = RouteFeeRetroRecalculator.RECEIPT_MONEY.equals(row.getKey().get(3));
            pay += own ? 0L : row.getValue()[0];
            collect += own ? 0L : row.getValue()[1];
            ownLess += own ? row.getValue()[0] : 0L;
            ownMore += own ? row.getValue()[1] : 0L;
        }
        long count = docs.stream().filter(d -> d.impactCent() != 0L).count();
        long partyCount = parties.rows().keySet().stream()
                .filter(k -> !"none".equals(k.get(1)) && !RouteFeeRetroRecalculator.RECEIPT_MONEY.equals(k.get(3))).map(k -> k.get(1) + "|" + k.get(2))
                .distinct().count();
        Set<String> originals = new LinkedHashSet<>();
        docs.stream().filter(d -> d.impactCent() != 0L && d.originalLabel() != null).forEach(d -> originals.add(d.originalLabel()));
        String summary = version.summary();
        String body = summary.contains("：") ? summary.substring(summary.indexOf('：') + 1) : summary;
        StringBuilder text = new StringBuilder(h.feeLabel()).append("追溯：").append(body);
        if (!originals.isEmpty()) {
            text.append("（原来 ").append(String.join("、", originals)).append(" 改 ").append(version.valueLabel()).append("）");
        }
        text.append("；").append(range(h, version)).append("；原因 ").append(RetroText.REASON_LABELS.get(h.reasonCategory())).append(" ")
                .append(h.reason()).append("；").append(count).append(" 笔，补 ").append(RetroText.money(pay)).append("、退 ")
                .append(RetroText.money(collect)).append("；凭证 ").append(h.evidenceAttachmentIds().size()).append(" 个；共 ")
                .append(partyCount).append(" 家");
        if (ownLess != 0L) {
            text.append("；各收款方自己少记手续费 ").append(RetroText.money(ownLess));
        }
        if (ownMore != 0L) {
            text.append("；各收款方自己多记手续费 ").append(RetroText.money(ownMore));
        }
        notes.forEach(n -> text.append("；").append(n));
        List<RetroIncentive> incentives = incentives(h);
        if (!incentives.isEmpty()) { // 须重新申请的，以最后批的那份为准
            RetroIncentive last = incentives.getLast();
            text.append("；凭追溯激励：").append(last.ticketCount()).append(" 张，娱乐平台公司多贴 ").append(RetroText.money(last.subsidyCent()));
        }
        return text.toString();
    }

    private RetroVersion version(RetroHead h) {
        try {
            return scopes.recalculator(h.configType(), h.configId()).version(h.configId());
        } catch (RuntimeException gone) {
            return null;
        }
    }

    private String statusLabel(RetroHead h) {
        String label = RetroText.STATUS_LABELS.getOrDefault(h.status(), h.status());
        if ("executed".equals(h.status()) && h.executedAt() != null) {
            LocalDate day = businessDays.businessDate(h.projectIds().isEmpty() ? null : h.projectIds().getFirst(), null, h.executedAt());
            label += scopes.recalculator(h.configType(), h.configId()).settledNote(h.id(), day);
        }
        return label;
    }

    private static String range(RetroHead h, RetroVersion version) {
        String range = RetroText.date(h.retroFrom()) + "至" + RetroText.date(h.retroTo());
        if (version != null && h.retroBefore() != null && h.retroTo().equals(version.effectiveFrom())) {
            range += "（" + RetroText.date(h.retroTo()) + "当天只收启用时刻 "
                    + h.retroBefore().atZone(LocalZone.ID).format(DateTimeFormatter.ofPattern("HH:mm")) + " 之前的单）";
        }
        return range;
    }

    private static RetroSummary summary(Integer count, Long impact, Integer unaffected, List<PartyRow> all) {
        List<PartyRow> parties = all.stream().filter(p -> !RouteFeeRetroRecalculator.RECEIPT_MONEY.equals(p.moneyKind())).toList();
        return new RetroSummary(count == null ? 0 : count, impact == null ? 0L : impact, unaffected == null ? 0 : unaffected,
                parties.stream().mapToLong(PartyRow::payCent).sum(), parties.stream().mapToLong(PartyRow::collectCent).sum());
    }

    /** 批时与执行时按（单据类型, 编号）全外连接：金额变了、不再列入、新列入（已-13、追-5）。 */
    private static List<RetroChange> changes(List<ItemRow> submitted, List<ItemRow> executed) {
        Map<String, ItemRow> before = JdbcSettlementConfigRetroRepository.byDocument(submitted);
        Map<String, ItemRow> after = JdbcSettlementConfigRetroRepository.byDocument(executed);
        Set<String> keys = new LinkedHashSet<>(before.keySet());
        keys.addAll(after.keySet());
        List<RetroChange> changes = new ArrayList<>();
        for (String key : keys) {
            ItemRow b = before.get(key);
            ItemRow a = after.get(key);
            long was = b == null ? 0L : b.impactCent();
            long now = a == null ? 0L : a.impactCent();
            if (was == now) {
                continue;
            }
            ItemRow any = a != null ? a : b;
            String change = was == 0L ? "added" : now == 0L ? "removed" : "changed";
            String text = switch (change) {
                case "added" -> "新列入，执行时 " + RetroText.impact(now);
                case "removed" -> "不再列入，批时 " + RetroText.impact(was);
                default -> "金额变了：批时 " + RetroText.impact(was) + "，执行时 " + RetroText.impact(now);
            };
            changes.add(new RetroChange(any.documentType(), any.documentId(), any.documentLabel(), change, any.documentLabel() + " " + text,
                    b == null ? null : was, a == null ? null : now));
        }
        return changes;
    }

    /** 按原来各版分列（追-36）。 */
    private static List<RetroOriginalGroup> byOriginal(List<ItemRow> affected) {
        Map<String, long[]> groups = new LinkedHashMap<>();
        for (ItemRow item : affected) {
            long[] g = groups.computeIfAbsent(item.originalLabel() == null ? "原来没配" : item.originalLabel(), k -> new long[3]);
            g[0]++;
            g[item.impactCent() > 0 ? 1 : 2] += Math.abs(item.impactCent());
        }
        List<RetroOriginalGroup> list = new ArrayList<>();
        groups.forEach((label, g) -> list.add(new RetroOriginalGroup(label, (int) g[0], g[1], g[2])));
        return list;
    }

    /** 各家各公司（追-45）；商户标未结异议（追-22）。 */
    private List<RetroParty> parties(List<PartyRow> rows, RetroText text) {
        Map<String, Boolean> disputes = new LinkedHashMap<>();
        return rows.stream().map(p -> new RetroParty(p.bucket(), RetroText.BUCKET_LABELS.get(p.bucket()), p.partyType(), p.partyId(),
                text.party(p.partyType(), p.partyId()), p.moneyKind(), RetroText.MONEY_KIND_LABELS.getOrDefault(p.moneyKind(), p.moneyKind()),
                p.payCent(), p.collectCent(), "merchant".equals(p.partyType())
                        && disputes.computeIfAbsent(p.partyId(), this::hasOpenDispute))).toList();
    }

    /** 未结异议（BSM:1323、BSM:1385）：投诉工单未关闭未取消，或已关闭但客户关怀部还没确认闭环；商户账单异议待处理。 */
    private boolean hasOpenDispute(String merchantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM merchant_service_work_orders w WHERE w.merchant_id = ? AND w.work_order_type = 'complaint'
                                 AND (w.status NOT IN ('closed', 'cancelled')
                                      OR (w.status = 'closed' AND NOT EXISTS (SELECT 1 FROM complaint_followups f
                                            WHERE f.chain = 'merchant_service' AND f.work_order_id = w.id AND f.loop_confirmed_at IS NOT NULL))))
                    OR EXISTS (SELECT 1 FROM merchant_bill_disputes d WHERE d.merchant_id = ? AND d.status = 'submitted')
                """, Boolean.class, merchantId, merchantId));
    }

    /** 范围逐月：封账、分红、跨年三种标记（追-33）。 */
    private List<RetroMonth> months(RetroHead h, List<ItemRow> items) {
        Set<String> bars = new TreeSet<>();
        items.forEach(i -> {
            if (i.merchantId() != null) {
                bars.add(i.merchantId());
            }
            if ("bar".equals(i.closeScopeType()) && i.closeScopeId() != null) {
                bars.add(i.closeScopeId());
            }
        });
        int year = (h.executedAt() != null ? h.executedAt() : Instant.now()).atZone(LocalZone.ID).getYear();
        String[] projects = h.projectIds().toArray(String[]::new);
        String[] merchants = bars.toArray(String[]::new);
        List<RetroMonth> months = new ArrayList<>();
        for (YearMonth m = YearMonth.from(h.retroFrom()); !m.isAfter(YearMonth.from(h.retroTo())); m = m.plusMonths(1)) {
            YearMonth month = m;
            boolean closed = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM finance_period_closes WHERE project_id = ANY (?) AND period_month = ?)
                    """, Boolean.class, projects, Date.valueOf(month.atDay(1))));
            boolean dividend = merchants.length > 0 && Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM dividend_statements WHERE merchant_id = ANY (?) AND kind = 'official'
                       AND status IN ('approved', 'paid') AND period_start <= ? AND period_end >= ?)
                    """, Boolean.class, merchants, Date.valueOf(month.atEndOfMonth()), Date.valueOf(month.atDay(1))));
            months.add(new RetroMonth(month.toString(), RetroText.month(month), closed, dividend, month.getYear() != year));
        }
        return months;
    }

    /** 对方结清两个方向（E1-R6、E1-R21；2026-12-02 E1-Q3「多出来的留在收款公司，页面写明多了多少」、E1-Q2a「已由最高权限关闭」）。 */
    private RetroCounterparty counterparty(RetroHead h, List<ItemRow> items, RetroText text) {
        List<CounterpartyRow> settlements = repository.counterparty(h.id());
        Instant lastRound = repository.events(h.id()).stream().filter(e -> Set.of("executed", "topped_up").contains(e.event()))
                .map(EventRow::createdAt).max(Instant::compareTo).orElse(null);
        boolean atRate = settlements.stream().anyMatch(CounterpartyRow::alreadyAtRate);
        // 别家自收的单不进系统数，与执行时 RetroCounterpartyAllocation.allocate 同口径（E1-R21 二；2026-12-02 RF-Q3「游乐公司等自收那部分不等登记」）
        List<ItemRow> counted = items.stream().filter(i -> !i.collectedByOthers()).toList();
        long up = counted.stream().mapToLong(i -> Math.max(i.impactCent(), 0L)).sum();
        long down = counted.stream().mapToLong(i -> Math.max(-i.impactCent(), 0L)).sum();
        long refunded = settlements.stream().mapToLong(CounterpartyRow::refundedCent).sum();
        long paid = settlements.stream().mapToLong(CounterpartyRow::paidCent).sum();
        List<CounterpartyRow> allocatedRows = lastRound == null ? List.of()
                : settlements.stream().filter(c -> !c.registeredAt().isAfter(lastRound)).toList();
        long refundedAllocated = allocatedRows.stream().mapToLong(CounterpartyRow::refundedCent).sum();
        long paidAllocated = allocatedRows.stream().mapToLong(CounterpartyRow::paidCent).sum();
        boolean closed = h.remainderClosedAt() != null;
        List<RetroCounterpartyDirection> directions = new ArrayList<>();
        if (up > 0 || refunded > 0) {
            directions.add(direction("refund", "对方该退", up, refunded, lastRound == null ? 0L : atRate ? up : Math.min(refundedAllocated, up),
                    lastRound != null, closed));
        }
        if (down > 0 || paid > 0) {
            directions.add(direction("pay", "我们该补", down, paid, lastRound == null ? 0L : atRate ? down : Math.min(paidAllocated, down),
                    lastRound != null, closed));
        }
        return new RetroCounterparty(directions, settlements.stream().map(c -> new RetroCounterpartySettlement(c.id(), c.alreadyAtRate(),
                c.refundedCent(), c.paidCent(), c.settledOn(), c.evidenceAttachmentIds(), c.note(), c.registeredBy(),
                text.person(c.registeredBy()), c.registeredAt())).toList());
    }

    private static RetroCounterpartyDirection direction(String direction, String label, long system, long registered, long allocated,
                                                        boolean executed, boolean closed) {
        long remaining = executed ? system - allocated : 0L;
        long over = Math.max(0L, registered - system);
        List<String> parts = new ArrayList<>();
        parts.add("系统应结 " + RetroText.money(system) + "，已登记 " + RetroText.money(registered) + "，已分 " + RetroText.money(allocated));
        if (remaining > 0) {
            parts.add(closed ? "还差 " + RetroText.money(remaining) + "，已由最高权限关闭" : "还差 " + RetroText.money(remaining) + "，等对方补来再补");
        }
        if (over > 0) {
            parts.add("登记多 " + RetroText.money(over) + "，留在收款公司");
        }
        return new RetroCounterpartyDirection(direction, label, system, registered, allocated, remaining, over, closed && remaining > 0,
                String.join("；", parts));
    }

    /** 受影响的日结（E1-R16）：每行对到该营业日该范围的日结；酒吧行认 bar 与 merchant 两个范围码。 */
    private List<RetroDailyClose> dailyCloses(String applicationId, RetroText text) {
        List<RetroDailyClose> list = new ArrayList<>();
        for (DayRow day : repository.days(applicationId)) {
            List<String> types = "bar".equals(day.scopeType()) ? List.of("bar", "merchant") : List.of(day.scopeType());
            List<String> ids = jdbc.queryForList("""
                    SELECT id FROM finance_daily_closes WHERE business_date = ? AND scope_id = ? AND scope_type = ANY (?) ORDER BY created_at LIMIT 1
                    """, String.class, Date.valueOf(day.businessDate()), day.scopeId(), types.toArray(String[]::new));
            String name = "bar".equals(day.scopeType()) ? text.merchant(day.scopeId()) : text.project(day.scopeId());
            list.add(new RetroDailyClose(ids.isEmpty() ? null : ids.getFirst(), day.scopeType(), day.scopeId(), name, day.businessDate(),
                    day.docCount(), day.payCent(), day.collectCent(), ids.isEmpty() ? "该日未做日结" : name + " " + RetroText.date(day.businessDate())
                    + " 日结"));
        }
        return list;
    }

    private static String reversedNote(RetroReversed rv) {
        if (rv == null) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        if (rv.reversedCent() != 0L) {
            parts.add("已冲回 " + RetroText.money(rv.reversedCent()));
        }
        // 第十八批 DH 段第 395 条 E1P-R6（追-17）：给了原因句的（券没核销就失效）只写原因句，不套「已退票」。
        if (rv.neverPostedCent() != 0L && (rv.note() == null || rv.note().isBlank())) {
            parts.add("已退票、未发生补退 " + RetroText.money(rv.neverPostedCent()));
        }
        if (rv.note() != null && !rv.note().isBlank()) {
            parts.add(rv.note());
        }
        return parts.isEmpty() ? null : String.join("；", parts);
    }
}
