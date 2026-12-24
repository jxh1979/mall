package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.EmployeeNoticeRecord;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.merchantportal.MerchantZoneNoticeService;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R15（追-25、追-44、已-14④；BSM:1597「凡涉及商户应收应付金额发生变化的事项一律短信通知」）：执行（含补分轮）提交后
 * 发的通知，预览与撤回不发。每家商户一条汇总短信；公司被补被退给该公司财务负责人发系统通知（持日结锁定权限、在用、有员工档案、归属该公司的人，
 * 取人同裁决 35）；员工本人与酒吧主理人发系统通知（主理人没有员工档案的挂商户专区）。通知编号由（申请、轮次、对象）派生，重放不重发。
 */
@Component
public class RetroNotices {

    private static final String FINANCE_LEAD_PERMISSION = "finance.daily_close.lock";

    private final JdbcTemplate jdbc;
    private final MerchantAmountChangeNotifier merchantNotifier;
    private final JdbcStaffRepository staffRepository;
    private final MerchantZoneNoticeService zoneNotices;
    private final InternalPriceScope companies;
    private final AuthorizationService auth;
    private final InternalPayDayService payDays;
    private final AuditEventService audit;
    private final JdbcSettlementConfigRetroRepository repository;

    public RetroNotices(JdbcTemplate jdbc, MerchantAmountChangeNotifier merchantNotifier, JdbcStaffRepository staffRepository,
                        MerchantZoneNoticeService zoneNotices, InternalPriceScope companies, AuthorizationService auth,
                        InternalPayDayService payDays, AuditEventService audit, JdbcSettlementConfigRetroRepository repository) {
        this.jdbc = jdbc;
        this.merchantNotifier = merchantNotifier;
        this.staffRepository = staffRepository;
        this.zoneNotices = zoneNotices;
        this.companies = companies;
        this.auth = auth;
        this.payDays = payDays;
        this.audit = audit;
        this.repository = repository;
    }

    /** 一轮执行后的全部通知，返回发出的条数。 */
    public int afterExecute(SettlementConfigRetroRecalculator r, RetroExecution exec, List<RetroDocument> docs) {
        String app = exec.applicationId();
        String round = String.valueOf(exec.round());
        String fee = exec.feeLabel().replace("费率", "");
        RetroText text = new RetroText(jdbc);
        String range = RetroText.date(exec.scope().from()) + "至" + RetroText.date(exec.scope().to());
        int sent = 0;
        Map<String, long[]> merchants = new TreeMap<>();
        Map<String, long[]> entities = new TreeMap<>();
        Map<String, long[]> employees = new TreeMap<>();
        exec.parties().rows().forEach((key, sums) -> {
            if (!"paid".equals(key.get(0))) {
                return;
            }
            Map<String, long[]> target = switch (key.get(1)) {
                case "merchant" -> "commission".equals(key.get(3)) || "dispatch".equals(key.get(3)) ? null : merchants;
                case "entity" -> entities;
                case "employee" -> employees;
                default -> null;
            };
            if (target != null) {
                long[] total = target.computeIfAbsent(key.get(2), k -> new long[2]);
                total[0] += sums[0];
                total[1] += sums[1];
            }
        });
        String change = originals(docs) + " 改 " + exec.scope().version().valueLabel();
        for (Map.Entry<String, long[]> m : merchants.entrySet()) {
            String body = r.merchantNotice(app, m.getKey());
            if (body == null) {
                body = fee + "追溯：" + change + "，" + range + "，" + payCollect(m.getValue(), "补给您 ", "应退 ");
            }
            LocalDate deadline = r.merchantObjectionDeadline(app, m.getKey());
            try {
                deadline = deadline != null ? deadline : payDays.schedule(InternalPayDayService.ROUTE_RETRO_ADJUSTMENT, firstProject(exec),
                        YearMonth.parse(exec.executionMonth()).atDay(1), exec.executedAt()).objectionDeadline();
            } catch (RuntimeException noRule) {
                // 规则缺失已由执行闸拦住；这里取不到就不写异议截止
            }
            merchantNotifier.notifyAfterCommit(m.getKey(), "adjustment", Math.abs(m.getValue()[0] - m.getValue()[1]), body, deadline, null,
                    null, "retro:" + app + ":" + round + ":" + m.getKey());
            sent++;
        }
        for (Map.Entry<String, long[]> e : entities.entrySet()) {
            sent += notifyCompanyFinance(app, e.getKey(), text.entity(e.getKey()) + "：" + fee + "追溯"
                    + payCollect(e.getValue(), "要补 ", "要退 ") + "，见追溯申请", "retro:" + app + ":" + round + ":" + e.getKey());
        }
        String month = RetroText.month(YearMonth.parse(exec.executionMonth()));
        for (Map.Entry<String, long[]> e : employees.entrySet()) {
            String body = r.employeeNotice(app, e.getKey());
            if (body == null) {
                String months = monthsOf(docs, e.getKey());
                long[] sums = e.getValue();
                body = fee + "追溯：" + months + "提成" + (sums[0] > 0 ? "补 " + RetroText.money(sums[0]) : "")
                        + (sums[0] > 0 && sums[1] > 0 ? "、" : "") + (sums[1] > 0 ? "扣回 " + RetroText.money(sums[1]) : "")
                        + "，计入 " + month + "工资";
            }
            sent += notifyEmployee(e.getKey(), body, "retro:" + app + ":" + round + ":" + e.getKey());
        }
        if (!employees.isEmpty()) {
            sent += notifyPrincipals(exec, docs, fee, range, text);
        }
        if (sent > 0) {
            audit.recordSuccess("settlement.config.retro_application.notified", "settlement.config.manage",
                    "settlement_config_retro_applications", app, null, null, Map.of("notified", sent, "round", exec.round()));
        }
        return sent;
    }

    /** 给公司财务负责人发系统通知；一个人都没有时只在申请详情（时间线）与审计里写「没找到财务负责人」，不另找人（E1-R15），返回 0、不报错。 */
    public int notifyCompanyFinance(String applicationId, String entityId, String text, String refKey) {
        int sent = 0;
        boolean found = false;
        for (Map<String, Object> user : jdbc.queryForList("""
                SELECT u.id, u.username, u.account_type, u.organization_id, u.merchant_id, u.status FROM access_users u
                 WHERE u.status = 'active' AND u.merchant_id IS NULL
                   AND EXISTS (SELECT 1 FROM staff_profiles s WHERE s.user_id = u.id AND s.status = 'active')
                 ORDER BY u.id
                """)) {
            String userId = (String) user.get("id");
            AccessActor actor = new AccessActor(userId, (String) user.get("username"), (String) user.get("account_type"),
                    (String) user.get("organization_id"), null, "active");
            if (entityId.equals(companies.companyOfUser(userId)) && auth.hasEffectivePermission(actor, FINANCE_LEAD_PERMISSION)) {
                found = true;
                sent += notifyEmployee(userId, text, refKey);
            }
        }
        if (!found) {
            String company = new RetroText(jdbc).entity(entityId);
            repository.event(applicationId, "finance_lead_missing", "system", company, null, null);
            audit.recordSuccess("settlement.config.retro_application.finance_lead_missing", "settlement.config.manage",
                    "settlement_config_retro_applications", applicationId, null, null,
                    Map.of("entity_id", entityId, "finance_lead_missing", company + "：没找到财务负责人"));
        }
        return sent;
    }

    /** 给员工本人发系统通知；没有员工档案的不发；同一 (refKey, 人) 只发一次。 */
    public int notifyEmployee(String userId, String text, String refKey) {
        String profile = staffRepository.findProfileByUserId(userId).map(p -> p.id()).orElse(null);
        if (profile == null) {
            return 0;
        }
        String id = "notice_" + UUID.nameUUIDFromBytes((refKey + "|" + userId).getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        if (staffRepository.findNoticeById(id).isPresent()) {
            return 0;
        }
        Instant now = Instant.now();
        staffRepository.saveNotice(new EmployeeNoticeRecord(id, profile, "system_notice", "追溯调整通知", text, false, "pending", null,
                "system", now, now));
        return 1;
    }

    /** 每家酒吧现在生效的分红方案主理人：本店合计补退与人数；主理人没有员工档案的挂该店商户专区。 */
    private int notifyPrincipals(RetroExecution exec, List<RetroDocument> docs, String fee, String range, RetroText text) {
        Map<String, Map<String, long[]>> byBar = new TreeMap<>();
        for (RetroDocument doc : docs) {
            long impact = doc.impactCent();
            if (impact == 0L || doc.payeeUserId() == null || !"bar".equals(doc.closeScopeType())) {
                continue;
            }
            long[] sums = byBar.computeIfAbsent(doc.closeScopeId(), k -> new TreeMap<>()).computeIfAbsent(doc.payeeUserId(), k -> new long[2]);
            sums[impact > 0 ? 0 : 1] += Math.abs(impact);
        }
        int sent = 0;
        for (Map.Entry<String, Map<String, long[]>> bar : byBar.entrySet()) {
            List<String> principals = jdbc.queryForList("""
                    SELECT principal_user_id FROM dividend_plans WHERE merchant_id = ? AND status = 'active'
                     ORDER BY effective_from DESC NULLS LAST, updated_at DESC LIMIT 1
                    """, String.class, bar.getKey());
            if (principals.isEmpty()) {
                continue;
            }
            long pay = bar.getValue().values().stream().mapToLong(s -> s[0]).sum();
            long collect = bar.getValue().values().stream().mapToLong(s -> s[1]).sum();
            String body = fee + "追溯：" + text.merchant(bar.getKey()) + " " + range + "，本店 " + bar.getValue().size() + " 人，"
                    + payCollect(new long[]{pay, collect}, "补 ", "扣回 ");
            String refKey = "retro:" + exec.applicationId() + ":" + exec.round() + ":principal:" + bar.getKey();
            String principal = principals.getFirst();
            if (staffRepository.findProfileByUserId(principal).isPresent()) {
                sent += notifyEmployee(principal, body, refKey);
            } else {
                String id = "mzn_" + UUID.nameUUIDFromBytes(refKey.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
                if (jdbc.queryForList("SELECT 1 FROM merchant_zone_notices WHERE id = ?", Integer.class, id).isEmpty()) {
                    zoneNotices.post(id, bar.getKey(), exec.applicationId(), "追溯调整通知", body, exec.executionDay());
                    sent++;
                }
            }
        }
        return sent;
    }

    private static String payCollect(long[] sums, String payWord, String collectWord) {
        String pay = sums[0] > 0 ? payWord + RetroText.money(sums[0]) : "";
        String collect = sums[1] > 0 ? collectWord + RetroText.money(sums[1]) : "";
        return pay.isEmpty() ? collect : collect.isEmpty() ? pay : pay + "、" + collect;
    }

    /** 范围里原来的各版（「0.60%、0.30%」），按出现先后去重。 */
    private static String originals(List<RetroDocument> docs) {
        Map<String, Boolean> labels = new LinkedHashMap<>();
        docs.stream().filter(d -> d.impactCent() != 0L && d.originalLabel() != null
                && !RouteFeeRetroRecalculator.RECEIPT_TYPE.equals(d.documentType())).forEach(d -> labels.put(d.originalLabel(), true));
        return labels.isEmpty() ? "原来的" : String.join("、", labels.keySet());
    }

    private static String monthsOf(List<RetroDocument> docs, String userId) {
        TreeSet<YearMonth> months = new TreeSet<>();
        docs.stream().filter(d -> userId.equals(d.payeeUserId()) && d.impactCent() != 0L).forEach(d -> months.add(YearMonth.from(d.businessDate())));
        return String.join("、", months.stream().map(RetroText::month).toList());
    }

    private static String firstProject(RetroExecution exec) {
        return new TreeSet<>(exec.scope().projectIds()).first();
    }
}
