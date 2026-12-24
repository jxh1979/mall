package com.complex.platform.aiprefill;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * 第 888 条 888-R2（BSM:1634「建议值与现有值并排显示，由人工逐条确认或修改」）：批次里的一条。确认人恒为批次发起人，不在行里另存。
 *
 * @param rowKey        行键，从 1 起的序号
 * @param objectId      业务对象编号（内部结算价＝条目编码），新增的为空
 * @param suggestStatus 取建议状态：待取 pending、有建议 suggested、没有建议 none
 * @param notice        提醒人看的中文说明，如已有待批草案
 * @param decision      人工决定：采用 accept、不要 skip，空＝还没确认
 * @param revision      每确认一次加一，提交时拼进幂等键
 * @param unchanged     确认的值与现有值相同，不用提交
 * @param resultId      原录入接口保存成功后的结果编号
 * @param optional      候选行（如还没勾的权限）：模型没提到就不用人确认，也不给页面看
 */
public record PrefillRow(String rowKey, String objectId, String title, List<Field> fields, String reason, String suggestStatus, String notice,
                         String decision, Instant confirmedAt, int revision, boolean unchanged, String resultId, boolean optional) {

    static final String PENDING = "pending";
    static final String SUGGESTED = "suggested";
    static final String NONE = "none";
    static final String ACCEPT = "accept";
    static final String SKIP = "skip";

    /**
     * 一个字段：type 为 text、amount（整数分）、date、number、choice（单选，三个值都是 {@link #choice} 的一对）；value 先放建议值或现有值，确认后就是确认值。
     */
    public record Field(String key, String label, String type, boolean required, boolean readOnly, Object current, Object suggested, Object value) {

        boolean single() {
            return "choice".equals(type);
        }

        /** 核人填的最终值，去首尾空格；不合法 400。 */
        Object checked(Object given) {
            Object value = given instanceof String text ? text.trim() : given;
            if (value == null || "".equals(value)) {
                if (required) {
                    throw invalid("请填" + label);
                }
                return null;
            }
            switch (type) {
                case "amount", "number" -> {
                    if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0) {
                        throw invalid(label + ("amount".equals(type) ? "须不小于 0、最多两位小数" : "须填不小于 0 的整数"));
                    }
                }
                case "date" -> {
                    try {
                        LocalDate.parse(String.valueOf(value));
                    } catch (DateTimeParseException error) {
                        throw invalid(label + "须是完整的年月日");
                    }
                }
                case "text" -> {
                    if (String.valueOf(value).length() > 200) {
                        throw invalid(label + "最长 200 字");
                    }
                }
                default -> {
                }
            }
            return value;
        }

        private static ApiException invalid(String message) {
            return ApiException.badRequest("VALIDATION_FAILED", message);
        }
    }

    /** 模型对一条给出的值（按字段键）与理由。 */
    public record Suggestion(Map<String, Object> values, String reason) {
    }

    public static PrefillRow fresh(String rowKey, String objectId, String title, List<Field> fields, String notice) {
        return new PrefillRow(rowKey, objectId, title, fields, null, PENDING, notice, null, null, 0, false, null, false);
    }

    /** 候选行：只有模型建议了才要人确认。 */
    public static PrefillRow candidate(String rowKey, String objectId, String title, List<Field> fields, String notice) {
        return new PrefillRow(rowKey, objectId, title, fields, null, PENDING, notice, null, null, 0, false, null, true);
    }

    /** 单选的值：原值和当时的中文名一起存，选项后来没了也看得到选的是什么。 */
    public static Map<String, String> choice(String value, String label) {
        return Map.of("value", value, "label", label);
    }

    /** 单选取原值，其余原样。 */
    public static Object raw(Object value) {
        return value instanceof Map<?, ?> choice ? choice.get("value") : value;
    }

    public Object value(String key) {
        return field(key).value();
    }

    public Object current(String key) {
        return field(key).current();
    }

    private Field field(String key) {
        return fields.stream().filter(f -> f.key().equals(key)).findFirst().orElseThrow();
    }

    boolean pending() {
        return PENDING.equals(suggestStatus);
    }

    /** 候选且没有建议：不给页面看，也不算进条数。 */
    boolean hidden() {
        return optional && !hasSuggestion();
    }

    /** 还等人确认；候选行问过 AI、没取到建议的不算。 */
    boolean undecided() {
        return decision == null && (pending() || !hidden());
    }

    boolean accepted() {
        return ACCEPT.equals(decision);
    }

    /** 已处理完：没取到建议的候选、不要、与现有相同、或已提交成功。 */
    boolean finished() {
        return hidden() || SKIP.equals(decision) || accepted() && (unchanged || resultId != null);
    }

    boolean hasSuggestion() {
        return SUGGESTED.equals(suggestStatus);
    }

    /** 确认的值就是建议值（有建议的字段逐个相同）。 */
    boolean asSuggested() {
        return fields.stream().allMatch(f -> f.suggested() == null || same(f.suggested(), f.value()));
    }

    /** 写入建议；值全空的只留理由，仍算没有建议。 */
    PrefillRow suggested(Suggestion suggestion) {
        List<Field> next = mapFields(f -> {
            Object given = suggestion.values().get(f.key());
            return given == null ? f : new Field(f.key(), f.label(), f.type(), f.required(), f.readOnly(), f.current(), given, given);
        });
        return new PrefillRow(rowKey, objectId, title, next, suggestion.reason(), suggestion.values().isEmpty() ? NONE : SUGGESTED, notice, decision,
                confirmedAt, revision, unchanged, resultId, optional);
    }

    PrefillRow suggestStatus(String status) {
        return new PrefillRow(rowKey, objectId, title, fields, reason, status, notice, decision, confirmedAt, revision, unchanged, resultId, optional);
    }

    /** 场景核过最终值后用它带出确认值。 */
    public PrefillRow withValues(Map<String, Object> values, String title, boolean unchanged) {
        List<Field> next = mapFields(f -> new Field(f.key(), f.label(), f.type(), f.required(), f.readOnly(), f.current(), f.suggested(),
                values.get(f.key())));
        return new PrefillRow(rowKey, objectId, title, next, reason, suggestStatus, notice, decision, confirmedAt, revision, unchanged, resultId, optional);
    }

    /** 记下人的决定；还没取到建议的不再去取。 */
    PrefillRow decided(String decision, Instant at) {
        return new PrefillRow(rowKey, objectId, title, fields, reason, pending() && decision != null ? NONE : suggestStatus, notice, decision,
                decision == null ? null : at, decision == null ? revision : revision + 1, ACCEPT.equals(decision) && unchanged, resultId, optional);
    }

    PrefillRow submitted(String resultId) {
        return new PrefillRow(rowKey, objectId, title, fields, reason, suggestStatus, notice, decision, confirmedAt, revision, unchanged, resultId, optional);
    }

    /** 现有值或提醒和重读的一样。 */
    boolean sameCurrent(PrefillRow reread) {
        return Objects.equals(notice, reread.notice)
                && fields.stream().allMatch(f -> same(f.current(), reread.current(f.key())));
    }

    /** 换成重读到的现有值与提醒，退回未确认；人填的值留着。 */
    PrefillRow reopened(PrefillRow reread) {
        List<Field> next = mapFields(f -> new Field(f.key(), f.label(), f.type(), f.required(), f.readOnly(), reread.current(f.key()), f.suggested(),
                f.value()));
        return new PrefillRow(rowKey, objectId, title, next, reason, suggestStatus, reread.notice, null, null, revision, false, resultId, optional);
    }

    PrefillRow reason(String text) {
        return new PrefillRow(rowKey, objectId, title, fields, text, suggestStatus, notice, decision, confirmedAt, revision, unchanged, resultId, optional);
    }

    private List<Field> mapFields(UnaryOperator<Field> change) {
        return fields.stream().map(change).toList();
    }

    /** 库里读回来的整数可能是 Integer 也可能是 Long，按数值比；单选只比原值。 */
    public static boolean same(Object a, Object b) {
        return a instanceof Number x && b instanceof Number y ? x.longValue() == y.longValue() : Objects.equals(raw(a), raw(b));
    }
}
