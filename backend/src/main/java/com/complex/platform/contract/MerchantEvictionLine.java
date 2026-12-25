package com.complex.platform.contract;

// 文件版本：V0.01

import com.complex.platform.access.staff.EmployeeNoticeRecord;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.complaint.ComplaintRecipients;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.TerminationSettlementPort;
import com.complex.platform.merchantportal.MerchantFeeStatementService;
import com.complex.platform.settlement.RetroText;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第 1119 条 1119-R2～R4（BSM:1348）：商户欠费的两条清退线。每次现算，不落表；到线只提醒人去办提前终止，系统不代办（BSM:1353 须填退租日、走多级审批）。
 * 以一家商户在一个综合体为单位，前提是有逾期未缴的按月账单；欠费与退租时押金要抵的是同一份名单（1220-R1），只留已过到期日的；
 * 押金照退租结算按实收封顶；一个月应缴取各项最近一期（DEC-R8-12）。两条线都不含等号（DEC-R8-43、51）。
 */
@Component
public class MerchantEvictionLine {

    static final String PERM = "contract.change.manage";
    private static final Logger log = LoggerFactory.getLogger(MerchantEvictionLine.class);

    /** 有逾期按月账单的（综合体，商户）与各自最早那张；台账没写综合体的按商户档案认。 */
    private static final String OVERDUE_UNITS = """
            SELECT * FROM (
                SELECT DISTINCT ON (p.id, m.id) p.id AS project_id, p.name AS project_name, m.id AS merchant_id, m.merchant_name, a.due_date
                  FROM ar_ap_items a
                  JOIN merchants m ON m.id = CASE WHEN a.source_type = 'ticket_points_issuance' THEN a.merchant_id ELSE a.counterparty_id END
                  JOIN projects p ON p.id = COALESCE(a.project_id, m.project_id)
                 WHERE a.direction = 'receivable' AND a.unpaid_amount_cent > 0 AND a.due_date < ? AND a.source_type IN %s
                   AND NOT EXISTS (SELECT 1 FROM ar_ap_items c WHERE c.origin_item_id = a.id)
                 ORDER BY p.id, m.id, a.due_date, a.id
            ) u ORDER BY due_date, merchant_name, merchant_id, project_id
            """.formatted(MerchantFeeStatementService.MONTHLY_FEES_SQL);

    /** 一家到线的商户；contractIds＝还能办提前终止的生效合同；crossingItemId＝按到期日从早到晚累加、让欠费越线的那张账单，只用来派生通知编号。 */
    public record Line(String projectId, String projectName, String merchantId, String merchantName, List<String> contractIds, long arrearsCent,
                       long depositCent, long monthlyCent, String reason, LocalDate oldestDueDate, @JsonIgnore String crossingItemId) {
    }

    private final JdbcTemplate jdbc;
    private final ContractRepository contracts;
    private final MerchantFeeStatementService feeStatements;
    private final TerminationSettlementPort settlements;
    private final ComplaintRecipients recipients;
    private final JdbcStaffRepository staff;
    private final AuditEventService audit;

    MerchantEvictionLine(JdbcTemplate jdbc, ContractRepository contracts, MerchantFeeStatementService feeStatements,
                         TerminationSettlementPort settlements, ComplaintRecipients recipients, JdbcStaffRepository staff, AuditEventService audit) {
        this.jdbc = jdbc;
        this.contracts = contracts;
        this.feeStatements = feeStatements;
        this.settlements = settlements;
        this.recipients = recipients;
        this.staff = staff;
        this.audit = audit;
    }

    /** asOf 当天到线的商户，最早到期的在前。 */
    public List<Line> lines(LocalDate asOf) {
        List<Line> reached = new ArrayList<>();
        for (Map<String, Object> unit : jdbc.queryForList(OVERDUE_UNITS, asOf)) {
            Line line = measure(unit, asOf);
            if (line != null) {
                reached.add(line);
            }
        }
        return reached;
    }

    private Line measure(Map<String, Object> unit, LocalDate asOf) {
        String project = (String) unit.get("project_id");
        String merchant = (String) unit.get("merchant_id");
        List<ContractRecord> all = contracts.listContractsByMerchant(merchant).stream().filter(c -> project.equals(c.projectId())).toList();
        List<ContractRecord> effective = all.stream().filter(c -> "effective".equals(c.lifecycleStatus())).toList();
        // 已在审退租、提前终止的不再催办；金额照全部合同算，免得剩下那份被误判。
        List<String> open = effective.stream().map(ContractRecord::id).filter(id -> !terminating(id)).toList();
        Map<String, String> owners = new HashMap<>();
        effective.forEach(c -> contracts.contractChainIds(c).forEach(id -> owners.put(id, c.id())));
        long monthly = open.isEmpty() ? 0 : feeStatements.recentMonthlyDueCent(merchant, project, owners);
        if (monthly <= 0) {
            return null;
        }
        long deposit = settlements.effectiveRefundableDeposit(merchant,
                effective.stream().mapToLong(c -> c.depositCent() == null ? 0 : c.depositCent()).sum());
        int months = contracts.depositRefundWaitSetting(project).arrearsMonths();
        long arrears = 0;
        String crossing = null;
        for (Map<String, Object> item : overdue(all, merchant, project, asOf)) {
            arrears += (Long) item.get("unpaid_amount_cent");
            if (crossing == null && arrears > Math.min(deposit - monthly, months * monthly)) {
                crossing = (String) item.get("id");
            }
        }
        if (crossing == null) {
            return null;
        }
        List<String> reasons = new ArrayList<>();
        if (deposit - arrears < monthly) {
            reasons.add("押金 " + RetroText.money(deposit) + "减去逾期欠费 " + RetroText.money(arrears) + "后，不够一个月应缴的 " + RetroText.money(monthly));
        }
        if (arrears > months * monthly) {
            // 进位取两位，刚过线的不会写成「折合 2.00 个月，超过 2 个月」。
            reasons.add("逾期欠费折合 " + BigDecimal.valueOf(arrears).divide(BigDecimal.valueOf(monthly), 2, RoundingMode.CEILING)
                    + " 个月应缴，超过约定的 " + months + " 个月");
        }
        return new Line(project, (String) unit.get("project_name"), merchant, (String) unit.get("merchant_name"), open,
                arrears, deposit, monthly, String.join("；", reasons), ((java.sql.Date) unit.get("due_date")).toLocalDate(), crossing);
    }

    private boolean terminating(String contractId) {
        return contracts.listChangesByContract(contractId).stream().anyMatch(change -> "pending".equals(change.approvalStatus())
                && ContractService.TERMINATION_CHANGE_TYPES.contains(change.changeType()));
    }

    private List<Map<String, Object>> overdue(List<ContractRecord> all, String merchant, String project, LocalDate asOf) {
        Set<String> items = new TreeSet<>(contracts.unpaidSettlementArForMerchant(merchant, null).keySet());
        all.forEach(c -> items.addAll(contracts.listUnpaidArIdsForContract(c.id(), null)));
        return jdbc.queryForList("SELECT id, unpaid_amount_cent FROM ar_ap_items WHERE id = ANY(?) AND due_date < ?"
                + " AND COALESCE(project_id, (SELECT project_id FROM merchants WHERE id = ?)) = ? ORDER BY due_date, id",
                items.toArray(String[]::new), asOf, merchant, project);
    }

    /** 每天出账后调一次：到线的给能发起合同变更、管得到该综合体的平台员工各发一条；编号由让欠费越线的那张账单派生，同一次到线每人只收一次。 */
    void remind(LocalDate asOf, Instant at) {
        List<Line> reached = lines(asOf);
        if (reached.isEmpty()) {
            return;
        }
        List<ComplaintRecipients.Recipient> holders = recipients.holders(PERM).stream().filter(holder -> holder.merchantId() == null).toList();
        for (Line line : reached) {
            try {
                remind(line, holders, at);
            } catch (RuntimeException exception) {
                log.warn("清退提醒没发成，商户 {}", line.merchantId(), exception);
            }
        }
    }

    private void remind(Line line, List<ComplaintRecipients.Recipient> holders, Instant at) {
        String title = "商户欠费到了清退线：" + line.merchantName();
        String body = line.projectName() + "的" + line.merchantName() + "：" + line.reason() + "。最早一张逾期账单 " + line.oldestDueDate()
                + " 到期。请到「合同生命周期工作台」的「变更与结算」办提前终止。";
        int notified = 0;
        for (ComplaintRecipients.Recipient holder : holders) {
            String id = "notice_" + UUID.nameUUIDFromBytes(("contract_eviction_line:" + line.projectId() + ":" + line.merchantId() + ":"
                    + line.crossingItemId() + ":" + holder.profileId()).getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
            // 存通知是覆盖写，会把已读改回未读，先查再存。
            if (!holder.reach().covers(line.projectId()) || staff.findNoticeById(id).isPresent()) {
                continue;
            }
            staff.saveNotice(new EmployeeNoticeRecord(id, holder.profileId(), "system_notice", title, body, false, "pending", null, "system", at, at));
            notified++;
        }
        if (notified > 0) {
            audit.recordSuccess("contract.eviction_line_reached", PERM, "merchant", line.merchantId(), null, null,
                    Map.of("project_id", line.projectId(), "arrears_cent", line.arrearsCent(), "deposit_cent", line.depositCent(),
                            "monthly_cent", line.monthlyCent(), "reason", line.reason(), "notified", notified));
        }
    }
}
