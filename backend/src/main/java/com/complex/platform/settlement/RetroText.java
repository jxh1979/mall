package com.complex.platform.settlement;

// 文件版本：V0.03

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.crypto.PiiCipher;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R6（已-15「全中文、不露编号」；追-12）：追溯申请各处文字里的名字与数字。静态方法只管格式；
 * 实例按名字查库，一次请求内缓存（每次 new 一个）。
 */
public final class RetroText {

    private final JdbcTemplate jdbc;
    private final PiiCipher pii;
    private final Map<String, String> cache = new HashMap<>();

    /** 只取商户、综合体、公司名；要取员工姓名（{@link #person}）的用带密钥的那个。 */
    public RetroText(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    public RetroText(JdbcTemplate jdbc, PiiCipher pii) {
        this.jdbc = jdbc;
        this.pii = pii;
    }

    /** 「1,600.00 元」（取绝对值，方向由调用方写「补」「退」）。 */
    public static String money(long cent) {
        return new DecimalFormat("#,##0.00").format(BigDecimal.valueOf(Math.abs(cent), 2)) + " 元";
    }

    /** 万分比写成百分比：2000→「20%」、38→「0.38%」。 */
    public static String bps(long bps) {
        return BigDecimal.valueOf(bps, 2).stripTrailingZeros().toPlainString() + "%";
    }

    public static String date(LocalDate day) {
        return day == null ? "" : day.getYear() + " 年 " + day.getMonthValue() + " 月 " + day.getDayOfMonth() + " 日";
    }

    public static String month(YearMonth month) {
        return month.getYear() + " 年 " + month.getMonthValue() + " 月";
    }

    /** 影响金额的中文：正「少补 X」、负「多退 X」、零「没差」。 */
    public static String impact(long cent) {
        return cent > 0 ? "少补 " + money(cent) : cent < 0 ? "多退 " + money(cent) : "没差";
    }

    /** 调整记录编号的中文去向（重算器没给的才用）。 */
    public static String ofRef(String ref) {
        if (ref == null || ref.isBlank()) {
            return null;
        }
        String text = null;
        for (String part : ref.split("\\+")) {
            String one = part.startsWith("month:") ? "差额列入 " + month(YearMonth.parse(part.substring(6))) + "通票分账单"
                    : "later".equals(part) ? "没入场的以后入场按新数分"
                    : part.startsWith("scr_") ? "已记提成台账，随工资发放或扣回"
                    : part.startsWith("arap_") ? "已记应收应付，按付账日收付" : null;
            if (one != null) {
                text = text == null ? one : text + "；" + one;
            }
        }
        return text;
    }

    public String merchant(String id) {
        return name("m:" + id, "SELECT merchant_name FROM merchants WHERE id = ?", id, "未登记的商户");
    }

    public String project(String id) {
        return name("p:" + id, "SELECT name FROM projects WHERE id = ?", id, "未登记的综合体");
    }

    public String entity(String id) {
        return name("e:" + id, "SELECT entity_name FROM business_entities WHERE id = ?", id, "未登记的公司");
    }

    /** 员工姓名；没有员工档案的写「未登记姓名」；账号已停用的加「（已离职）」。 */
    public String person(String userId) {
        if (userId == null) {
            return "";
        }
        if (SessionIssuer.MASTER_USER_ID.equals(userId)) {
            return "最高权限";
        }
        if ("system".equals(userId)) {
            return "系统";
        }
        return cache.computeIfAbsent("u:" + userId, k -> {
            List<String> names = jdbc.queryForList("SELECT name FROM staff_profiles WHERE user_id = ? ORDER BY updated_at DESC LIMIT 1",
                    String.class, userId);
            String name = pii.decrypt(names.isEmpty() ? null : names.getFirst());
            name = name == null || name.isBlank() ? "未登记姓名" : name;
            List<String> status = jdbc.queryForList("SELECT status FROM access_users WHERE id = ?", String.class, userId);
            return !status.isEmpty() && !"active".equals(status.getFirst()) ? name + "（已离职）" : name;
        });
    }

    /** 各家汇总的对方名字。 */
    public String party(String partyType, String partyId) {
        return switch (partyType) {
            case "merchant" -> merchant(partyId);
            case "entity" -> entity(partyId);
            case "employee" -> person(partyId);
            default -> "客人还没入场";
        };
    }

    public String projects(List<String> ids) {
        return String.join("、", ids.stream().map(this::project).toList());
    }

    private String name(String key, String sql, String id, String missing) {
        if (id == null) {
            return "";
        }
        return cache.computeIfAbsent(key, k -> {
            List<String> names = jdbc.queryForList(sql, String.class, id);
            return names.isEmpty() || names.getFirst() == null ? missing : names.getFirst();
        });
    }

    public static final Map<String, String> REASON_LABELS = Map.of("late_contract", "合同晚签", "entry_error", "录错", "missing_config", "漏配");

    public static final Map<String, String> MONEY_KIND_LABELS = Map.ofEntries(Map.entry("exclusive", "单店门票结付"),
            Map.entry("pooled", "通票分账"), Map.entry("inter_entity", "组合通票域间份额"), Map.entry("unverified", "到期未核销票款归属"),
            Map.entry("service_fee", "服务费"), Map.entry("gift_drink", "通票送酒"), Map.entry("exclusive_item", "通票指定本店的套餐"),
            Map.entry("amusement_entry", "游乐入场"), Map.entry("compensation", "补偿给客人的"), Map.entry("voucher", "客人拿券领的"),
            Map.entry("commission", "提成"), Map.entry("dispatch", "派驻、营销人员提成拨付"),
            Map.entry("incentive_subsidy", "超池补贴（娱乐平台公司出）"), Map.entry("receipt_fee", "门票以外收款的手续费"));

    public static final Map<String, String> BUCKET_LABELS = Map.of("paid", "付给各家各公司的", "self", "归各收款方自己的，不产生补退",
            "pending", "客人还没入场、先挂着的");

    public static final Map<String, String> STATUS_LABELS = Map.of("pending_execute", "已算好，待最高权限执行",
            "pending_review", "待最高权限审批", "approved", "已批准，等登记对方结清后执行", "returned", "已退回，改好再交",
            "withdrawn", "已撤回", "abandoned", "已作废（最高权限点了不执行）", "executed", "已执行");

    public static final Map<String, String> EVENT_LABELS = Map.of("submitted", "提交", "resubmitted", "改后再交", "returned", "退回",
            "withdrawn", "撤回", "approved", "批准", "counterparty_settled", "登记对方结清", "executed", "执行",
            "topped_up", "对方补来再补", "abandoned", "不执行了", "finance_lead_missing", "没找到财务负责人");
}
