package com.complex.platform.aiprefill;

// 文件版本：V0.01

import com.complex.platform.common.PiiTextRedactor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 第 888 条 888-R1（PGM:686 个人信息：姓名、手机号、证件信息、住址、支付账号等）：文字送本机模型前先按标签隐去人名、住址、账户，再过
 * {@link PiiTextRedactor}；隐去后的文字会显示在页面上，占位一律中文（PGM:287）。
 * shortcut: 没带标签的人名认不出来，要识别时接本机的姓名识别。
 */
public final class PrefillTextRedactor {

    private static final int REASON_MAX = 30;
    private static final String NO_REASON = "没有写清理由";

    // 长标签排在前面，免得「法定代表人」只命中「代表人」。
    private static final String PERSON =
            "法定代表人|紧急联系人|委托代理人|法人代表|授权代表|代表人|负责人|联系人|收件人|经办人|代理人|经营者|业主|投资人|姓名|签字";
    private static final String PLACE_OR_ACCOUNT = "通讯地址|住所|住址|地址|开户行|户名|账号|账户";
    private static final String PARTY = "甲方|乙方|出租方|承租方";
    private static final String GAP = "[ \\t\\u3000]*";
    /** 换到下一个逗号、分号、句号、换行或下一个标签为止。 */
    private static final String VALUE = "(?:(?!" + PERSON + "|" + PLACE_OR_ACCOUNT + "|" + PARTY + "|\\.(?:\\s|$))[^,，;；。\\r\\n])+";
    private static final Pattern LABELED = Pattern.compile("(" + PERSON + "|" + PLACE_OR_ACCOUNT + ")(" + GAP + "[:：]?" + GAP + ")" + VALUE);
    /** 甲方、乙方后面要有冒号或空白隔开才算写的是谁，免得「甲方应当……」这类条文被换掉。 */
    private static final Pattern PARTY_NAMED = Pattern.compile("(" + PARTY + ")(" + GAP + "[:：]" + GAP + "|[ \\t\\u3000]+)(" + VALUE + ")");
    private static final Pattern ORGANIZATION = Pattern.compile("公司|店|中心|部|厂|行|社|院|馆");
    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    private PrefillTextRedactor() {
    }

    public static String redact(String text) {
        String redacted = LABELED.matcher(text).replaceAll("$1$2（已隐去）");
        redacted = PARTY_NAMED.matcher(redacted).replaceAll(named -> {
            String who = named.group(3).trim();
            return Matcher.quoteReplacement(who.length() > 20 || ORGANIZATION.matcher(who).find() ? named.group()
                    : named.group(1) + named.group(2) + "（已隐去）");
        });
        return PiiTextRedactor.redactAndTruncate(redacted, Integer.MAX_VALUE).value()
                .replace("[PHONE_REDACTED]", "（已隐去手机号）").replace("[ID_REDACTED]", "（已隐去证件号）")
                .replace("[CARD_REDACTED]", "（已隐去账号）").replace("[EMAIL_REDACTED]", "（已隐去邮箱）")
                .replace("[SECRET_REDACTED]", "（已隐去）");
    }

    /** 建议理由入库前的处理：没有中文字的换成「没有写清理由」，隐去个人信息，截到 30 字。 */
    public static String reason(String text) {
        if (text == null || !CJK.matcher(text).find()) {
            return NO_REASON;
        }
        String redacted = redact(text.trim());
        return redacted.length() > REASON_MAX ? redacted.substring(0, REASON_MAX) : redacted;
    }
}
