package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.common.Hashing;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R7、E1-R8：追溯差额挂应收应付的唯一写法（五类直接挂账的、月结过账的、卡座提成派驻拨付都走它）。
 *
 * <p>沿用原来那类来源（正额取补的那类、负额取退的那类，由调用方给）；补一条、退一条，绝不净额（追-52）；会计月一律执行月（追-47、追-46、已-5）；
 * 到期日走一条可配规则「追溯补退」retro_adjustment（追-54 所选 A「付账日另给一条可配的规则」，补付、追收、冲回共用），给了到期日的照用、不固化
 * （卡座提成下一个付账日，已-10；送酒、券照原单，追-161）；款项中文名 display_label（追-64）；商户要退的另挂应收（追-53），不判准入与商户状态（追-56）。
 * 预览不推付账日、不写付款时点固化行、到期日写空（预览本来就回滚）。冲回另记一行、方向取反、记冲回当月（追-55）。
 */
@Component
public class RetroLedger {

    static final String SOURCE = "settlement_config_retro_application";

    /** lineLabel 只许这些（追-182、追-66）。 */
    static final List<String> LINE_LABELS = List.of("单店门票结付", "通票分账", "组合通票域间份额", "通票餐饮零售代付", "到期未核销票款归属",
            "单店门票综合服务费", "通票送酒", "通票指定本店的套餐", "游乐入场", "补偿给客人的", "客人拿券领的", "派驻、营销人员提成", "员工提成");

    private static final Map<String, String> REVERSE_SOURCE = Map.of("ticket_distribution", "ticket_distribution_recovery",
            "ticket_distribution_recovery", "ticket_distribution", "compensation_fulfillment", "compensation_fulfillment_recovery",
            "compensation_fulfillment_recovery", "compensation_fulfillment");

    private final JdbcTemplate jdbc;
    private final FinanceRepository financeRepository;
    private final InternalPayDayService payDays;

    public RetroLedger(JdbcTemplate jdbc, FinanceRepository financeRepository, InternalPayDayService payDays) {
        this.jdbc = jdbc;
        this.financeRepository = financeRepository;
        this.payDays = payDays;
    }

    /** 一条追溯台账：signedCent 正＝补付（应付）、负＝追收（应收）；dueDate 空＝按 retro_adjustment 推并固化。 */
    public record Entry(String applicationId, String moneyKind, long signedCent, String counterpartyType, String counterpartyId,
                        String merchantId, String projectId, String scheduleProjectId, String sourceType, String sourceId,
                        List<String> months, String accountingMonth, LocalDate dueDate, String lineLabel, String displayLabel,
                        Long retroCent, String ourEntityId) {
    }

    /** 冲回：reversalKey 这一次冲回唯一；sourceId 空＝'rtr_'＋散列(被冲行|reversalKey)；dueDate 空＝冲回当时按 retro_adjustment 重推。 */
    public record ReverseEntry(String reversedItemId, long amountCent, String reason, String reversalKey, String sourceId,
                               String accountingMonth, LocalDate dueDate) {
    }

    public static String adjustId(String applicationId, String sourceType, String sourceId) {
        return "arap_rta_" + adjustCode(applicationId, sourceType, sourceId);
    }

    private static String adjustCode(String applicationId, String sourceType, String sourceId) {
        return Hashing.idempotencyCode(applicationId + "|" + sourceType + "|" + sourceId + "|adjust");
    }

    /** 挂一条；金额为 0 不写、返回 null；同一编号重放不重写，返回编号。 */
    public String post(RetroExecution exec, Entry e) {
        return write(exec, e, null);
    }

    /**
     * 第十八批 DH 段第 395 条 E1-R10 六（追-55）：结算单上的追溯冲回行另记一行——金额负＝冲回以前补付的（应收，base_side=pay），金额正＝冲回以前追收的
     * （应付，base_side=collect）；款项名写「追溯冲回」，reversesItemId＝所冲的差额行往来（可为空）。
     */
    public String postReversal(RetroExecution exec, Entry e, String reversesItemId) {
        return write(exec, e, reversesItemId == null ? "" : reversesItemId);
    }

    /** reverses 为空＝差额行（adjust）；非空（含空串＝找不到所冲行）＝冲回行。 */
    private String write(RetroExecution exec, Entry e, String reverses) {
        if (e.signedCent() == 0L) {
            return null;
        }
        boolean reversal = reverses != null;
        String code = reversal ? Hashing.idempotencyCode(e.applicationId() + "|" + e.sourceType() + "|" + e.sourceId() + "|reversal")
                : adjustCode(e.applicationId(), e.sourceType(), e.sourceId());
        String id = (reversal ? "arap_rtr_" : "arap_rta_") + code;
        if (exists(id)) {
            return id;
        }
        boolean payable = e.signedCent() > 0;
        long amount = Math.abs(e.signedCent());
        Instant now = exec.executedAt();
        LocalDate due = e.dueDate();
        InternalPayDayService.Schedule schedule = null;
        if (due == null && !exec.preview()) {
            schedule = payDays.schedule(InternalPayDayService.ROUTE_RETRO_ADJUSTMENT, e.scheduleProjectId(),
                    YearMonth.parse(e.accountingMonth()).atDay(1), now);
            due = schedule.dueDate();
        } else if (due == null) {
            due = exec.executionDay(); // 预览在保存点里回滚，不推付账日；只为过 due_date 非空约束
        }
        String label = e.displayLabel() != null ? e.displayLabel()
                : e.lineLabel() + "（" + exec.feeLabel() + (reversal ? "追溯冲回" : payable ? "追溯补付" : "追溯追收") + "）";
        ArApItemRecord item = new ArApItemRecord(id, (reversal ? "追溯冲回-" : "追溯调整-") + code, payable ? "payable" : "receivable",
                e.counterpartyId(),
                e.sourceType(), e.sourceId(), amount, 0L, amount, "CNY", due, e.accountingMonth(),
                payable ? "pending_payment" : "pending_collection", now, now, e.merchantId(), e.projectId(), null, null, label);
        financeRepository.appendArApItem(item);
        financeRepository.saveArApItemSource(new ArApItemSourceRecord("arap_src_" + id, id, SOURCE, e.applicationId(), amount, now));
        insertLedger(id, e.applicationId(), reversal ? "reversal" : "adjust", payable != reversal ? "pay" : "collect",
                reversal && !reverses.isEmpty() ? reverses : null, e.moneyKind(), e.months(), e.retroCent(), e.ourEntityId(), now);
        if (schedule != null) {
            payDays.record(item, schedule, e.scheduleProjectId());
        }
        return id;
    }

    /** 冲回一条：方向取反、来源按映射、项目商户往来对方照被冲行；同一 (被冲行, reversalKey) 重放不双冲。 */
    public String reverse(ReverseEntry e) {
        String code = Hashing.idempotencyCode(e.reversedItemId() + "|" + e.reversalKey());
        String id = "arap_rtr_" + code;
        if (exists(id) || e.amountCent() == 0L) {
            return id;
        }
        Map<String, Object> original = jdbc.queryForMap("""
                SELECT i.direction, i.counterparty_id, i.source_type, i.merchant_id, i.project_id, i.display_label,
                       l.application_id, l.base_side, l.money_kind, l.original_months, l.our_entity_id
                  FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id WHERE i.id = ?
                """, e.reversedItemId());
        boolean payable = !"payable".equals(original.get("direction"));
        String sourceType = REVERSE_SOURCE.getOrDefault((String) original.get("source_type"), (String) original.get("source_type"));
        String sourceId = e.sourceId() != null ? e.sourceId() : "rtr_" + code;
        String project = (String) original.get("project_id");
        long amount = Math.abs(e.amountCent());
        Instant now = Instant.now();
        LocalDate due = e.dueDate();
        InternalPayDayService.Schedule schedule = null;
        if (due == null) {
            schedule = payDays.schedule(InternalPayDayService.ROUTE_RETRO_ADJUSTMENT, project, YearMonth.parse(e.accountingMonth()).atDay(1),
                    now);
            due = schedule.dueDate();
        }
        String label = original.get("display_label") == null ? null
                : ((String) original.get("display_label")).replaceAll("追溯(补付|追收)）$", "追溯冲回）");
        ArApItemRecord item = new ArApItemRecord(id, "追溯冲回-" + code, payable ? "payable" : "receivable",
                (String) original.get("counterparty_id"), sourceType, sourceId, amount, 0L, amount, "CNY", due, e.accountingMonth(),
                payable ? "pending_payment" : "pending_collection", now, now, (String) original.get("merchant_id"), project, null, null,
                label);
        financeRepository.appendArApItem(item);
        String application = (String) original.get("application_id");
        financeRepository.saveArApItemSource(new ArApItemSourceRecord("arap_src_" + id, id, SOURCE, application, amount, now));
        Object months = original.get("original_months");
        List<String> monthList = months instanceof java.sql.Array array ? toList(array) : List.of();
        insertLedger(id, application, "reversal", (String) original.get("base_side"), e.reversedItemId(), (String) original.get("money_kind"),
                monthList, null, (String) original.get("our_entity_id"), now);
        if (schedule != null) {
            payDays.record(item, schedule, project);
        }
        return id;
    }

    private boolean exists(String id) {
        return !jdbc.queryForList("SELECT 1 FROM ar_ap_items WHERE id = ?", Integer.class, id).isEmpty();
    }

    private void insertLedger(String itemId, String applicationId, String entry, String baseSide, String reverses, String moneyKind,
                              List<String> months, Long retroCent, String ourEntityId, Instant now) {
        String[] sorted = new TreeSet<>(months == null ? List.of() : months).toArray(String[]::new);
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, reverses_item_id, money_kind,
                        original_months, retro_cent, our_entity_id, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (ar_ap_item_id) DO NOTHING
                    """);
            statement.setString(1, itemId);
            statement.setString(2, applicationId);
            statement.setString(3, entry);
            statement.setString(4, baseSide);
            statement.setString(5, reverses);
            statement.setString(6, moneyKind);
            statement.setArray(7, connection.createArrayOf("text", sorted));
            statement.setObject(8, retroCent);
            statement.setString(9, ourEntityId);
            statement.setTimestamp(10, Timestamp.from(now));
            return statement;
        });
    }

    private static List<String> toList(java.sql.Array array) {
        try {
            return List.of((String[]) array.getArray());
        } catch (java.sql.SQLException error) {
            throw new IllegalStateException(error);
        }
    }
}
