package com.complex.platform.aiprefill;

// 文件版本：V0.01

import java.time.Instant;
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
 */
public record PrefillRow(String rowKey, String objectId, String title, List<Field> fields, String reason, String suggestStatus, String notice,
                         String decision, Instant confirmedAt, int revision, boolean unchanged, String resultId) {

    static final String PENDING = "pending";
    static final String SUGGESTED = "suggested";
    static final String NONE = "none";
    static final String ACCEPT = "accept";
    static final String SKIP = "skip";

    /** 一个字段：type 为 text、amount（整数分）、date、number；value 先放建议值或现有值，确认后就是确认值。 */
    public record Field(String key, String label, String type, boolean required, boolean readOnly, Object current, Object suggested, Object value) {
    }

    /** 模型对一条给出的值（按字段键）与理由。 */
    public record Suggestion(Map<String, Object> values, String reason) {
    }

    public static PrefillRow fresh(String rowKey, String objectId, String title, List<Field> fields, String notice) {
        return new PrefillRow(rowKey, objectId, title, fields, null, PENDING, notice, null, null, 0, false, null);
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

    boolean accepted() {
        return ACCEPT.equals(decision);
    }

    /** 已处理完：不要、与现有相同、或已提交成功。 */
    boolean finished() {
        return SKIP.equals(decision) || accepted() && (unchanged || resultId != null);
    }

    boolean hasSuggestion() {
        return SUGGESTED.equals(suggestStatus);
    }

    /** 确认的值就是建议值（有建议的字段逐个相同）。 */
    boolean asSuggested() {
        return fields.stream().allMatch(f -> f.suggested() == null || same(f.suggested(), f.value()));
    }

    PrefillRow suggested(Suggestion suggestion) {
        List<Field> next = mapFields(f -> {
            Object given = suggestion.values().get(f.key());
            return given == null ? f : new Field(f.key(), f.label(), f.type(), f.required(), f.readOnly(), f.current(), given, given);
        });
        return new PrefillRow(rowKey, objectId, title, next, suggestion.reason(), SUGGESTED, notice, decision, confirmedAt, revision, unchanged, resultId);
    }

    PrefillRow suggestStatus(String status) {
        return new PrefillRow(rowKey, objectId, title, fields, reason, status, notice, decision, confirmedAt, revision, unchanged, resultId);
    }

    /** 场景核过最终值后用它带出确认值。 */
    public PrefillRow withValues(Map<String, Object> values, String title, boolean unchanged) {
        List<Field> next = mapFields(f -> new Field(f.key(), f.label(), f.type(), f.required(), f.readOnly(), f.current(), f.suggested(),
                values.get(f.key())));
        return new PrefillRow(rowKey, objectId, title, next, reason, suggestStatus, notice, decision, confirmedAt, revision, unchanged, resultId);
    }

    /** 记下人的决定；还没取到建议的不再去取。 */
    PrefillRow decided(String decision, Instant at) {
        return new PrefillRow(rowKey, objectId, title, fields, reason, pending() && decision != null ? NONE : suggestStatus, notice, decision,
                decision == null ? null : at, decision == null ? revision : revision + 1, ACCEPT.equals(decision) && unchanged, resultId);
    }

    PrefillRow submitted(String resultId) {
        return new PrefillRow(rowKey, objectId, title, fields, reason, suggestStatus, notice, decision, confirmedAt, revision, unchanged, resultId);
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
        return new PrefillRow(rowKey, objectId, title, next, reason, suggestStatus, reread.notice, null, null, revision, false, resultId);
    }

    PrefillRow reason(String text) {
        return new PrefillRow(rowKey, objectId, title, fields, text, suggestStatus, notice, decision, confirmedAt, revision, unchanged, resultId);
    }

    private List<Field> mapFields(UnaryOperator<Field> change) {
        return fields.stream().map(change).toList();
    }

    /** 库里读回来的整数可能是 Integer 也可能是 Long，按数值比。 */
    public static boolean same(Object a, Object b) {
        return a instanceof Number x && b instanceof Number y ? x.longValue() == y.longValue() : Objects.equals(a, b);
    }
}
