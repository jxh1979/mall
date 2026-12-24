package com.complex.platform.aiprefill;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 第 888 条 888-R2：一个用「AI 预填」的业务事项。实现类放在各自业务包，由 {@link AiPrefillService} 按场景码收集；
 * 真正的业务写入不在这里，由页面调原录入接口，原权限、原审批照旧（BSM:1634「提交后仍按该事项原有的审批执行」）。
 */
public interface PrefillScene {

    /** 批次属于哪个商户或经营主体；权限、合同这类不归某一家的两项都空。 */
    record Owner(String merchantId, String providerEntityId) {
    }

    /** 起始区填的内容：人勾选的已有对象编号、新增的条目（键同行字段）、整批共用的输入。 */
    record Start(List<String> itemKeys, List<Map<String, Object>> newItems, Map<String, Object> input) {

        /** 取一项必填的文字。 */
        public String text(String key, String label, int max) {
            String text = input != null && input.get(key) instanceof String given ? given.trim() : "";
            if (text.isEmpty() || text.length() > max) {
                throw ApiException.badRequest("VALIDATION_FAILED", text.isEmpty() ? "请填写" + label : label + "最多 " + max + " 字");
            }
            return text;
        }
    }

    String code();

    /** 原录入接口的提交权限码，留痕用。 */
    String permissionCode(String target);

    /** 一次送模型几条的初始值。 */
    int callSize();

    /** 核本人能不能给这个对象做预填：不能就抛 ApiException，中文文案直接给人看。只核验，不扣单次授权。 */
    Owner requireAccess(String target);

    /** 看一个批次须过的查看闸（审计查看也过）。 */
    void requireViewable(PrefillBatch batch);

    /** 别人来看时，理由里会不会带出他没权看的数（如进货价）。 */
    default boolean reasonVisible(PrefillBatch batch) {
        return true;
    }

    /** 整批共用、要随批次留着的输入，须已隐去个人信息；没有的返回空。 */
    default Map<String, Object> input(Start start) {
        return null;
    }

    List<PrefillRow> rows(Owner owner, String target, Start start);

    /** 单选字段的可选项，按字段键给；每项用 {@link PrefillRow#choice}。 */
    default Map<String, List<Map<String, String>>> choices(PrefillBatch batch) {
        return Map.of();
    }

    String systemPrompt();

    /** 拼这几条的提示词，按 1 起的序号指代；内容须已脱敏。 */
    String prompt(PrefillBatch batch, List<PrefillRow> rows);

    /** 按行键给出能用的建议，不合法的那几条不放进来；单选只给原值。整段不是约定的结构返回 null。 */
    Map<String, PrefillRow.Suggestion> parse(PrefillBatch batch, List<PrefillRow> rows, JsonNode content);

    /** 核人工最终值，不合法 400；没交的字段沿用原值，返回带确认值的行。 */
    default PrefillRow accept(PrefillBatch batch, PrefillRow row, Map<String, Object> values) {
        Map<String, Object> next = new HashMap<>();
        boolean unchanged = true;
        for (PrefillRow.Field field : row.fields()) {
            Object value = field.readOnly() ? field.value() : field.checked(values.containsKey(field.key()) ? values.get(field.key()) : field.value());
            next.put(field.key(), value);
            unchanged &= PrefillRow.same(value, field.current());
        }
        return row.withValues(next, row.title(), unchanged);
    }

    /** 重读现有值，行数与次序不变。 */
    default List<PrefillRow> reread(PrefillBatch batch, List<PrefillRow> rows) {
        return rows;
    }

    /** 核原录入接口返回的结果编号确是这一条的，不是就 400。 */
    void requireResult(PrefillBatch batch, PrefillRow row, String resultId);

    /** 名称比对用：全半角统一、去掉空白、转小写。 */
    static String plain(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }
}
