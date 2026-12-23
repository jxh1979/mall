package com.complex.platform.aiprefill;

// 文件版本：V0.01

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

/**
 * 第 888 条 888-R2：一个用「AI 预填」的业务事项。实现类放在各自业务包，由 {@link AiPrefillService} 按场景码收集；
 * 真正的业务写入不在这里，由页面调原录入接口，原权限、原审批照旧（BSM:1634「提交后仍按该事项原有的审批执行」）。
 */
public interface PrefillScene {

    /** 批次属于哪个商户或经营主体，二者恰有其一。 */
    record Owner(String merchantId, String providerEntityId) {
    }

    /** 起始区填的内容：人勾选的已有对象编号、新增的条目（键同行字段）、整批共用的输入。 */
    record Start(List<String> itemKeys, List<Map<String, Object>> newItems, Map<String, Object> input) {
    }

    String code();

    /** 原录入接口的提交权限码，留痕用。 */
    String permissionCode();

    /** 一次送模型几条的初始值。 */
    int callSize();

    /** 核本人能不能给这个对象做预填：不能就抛 ApiException，中文文案直接给人看。只核验，不扣单次授权。 */
    Owner requireAccess(String target);

    /** 看一个批次须过的查看闸（审计查看也过）。 */
    void requireViewable(PrefillBatch batch);

    /** 别人来看时，理由里会不会带出他没权看的数（如进货价）。 */
    boolean reasonVisible(PrefillBatch batch);

    List<PrefillRow> rows(Owner owner, Start start);

    String systemPrompt();

    /** 拼这几条的提示词，按 1 起的序号指代；内容须已脱敏。 */
    String prompt(PrefillBatch batch, List<PrefillRow> rows);

    /** 按行键给出能用的建议，不合法的那几条不放进来；整段不是约定的结构返回 null。 */
    Map<String, PrefillRow.Suggestion> parse(List<PrefillRow> rows, JsonNode content);

    /** 核人工最终值，不合法 400；返回带确认值的行。 */
    PrefillRow accept(PrefillBatch batch, PrefillRow row, Map<String, Object> values);

    /** 重读现有值，行数与次序不变。 */
    List<PrefillRow> reread(PrefillBatch batch, List<PrefillRow> rows);

    /** 核原录入接口返回的结果编号确是这一条的，不是就 400。 */
    void requireResult(PrefillBatch batch, PrefillRow row, String resultId);
}
