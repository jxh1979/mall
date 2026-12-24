package com.complex.platform.aiprefill;

// 文件版本：V0.02

import com.complex.platform.common.PiiTextRedactor;
import java.text.Normalizer;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 第 888 条 888-R1（PGM:686 个人信息：姓名、手机号、证件信息、住址、支付账号等）：文字送本机模型前先按标签隐去人名、住址、账户，再过
 * {@link PiiTextRedactor}；隐去后的文字会显示在页面上，占位一律中文（PGM:287）。
 * shortcut: 没带标签、或标签和名字不在同一行的人名认不出来，要识别时接本机的姓名识别。
 */
public final class PrefillTextRedactor {

    private static final int REASON_MAX = 30;
    private static final String NO_REASON = "没有写清理由";

    // 长标签排在前面，免得「法定代表人」只命中「代表人」；「经营者名称」后面是店名，不是人名。
    private static final String PERSON =
            "法定代表人|紧急联系人|委托代理人|法人代表|授权代表|代表人|负责人|联系人|收件人|经办人|代理人|经营者(?!名称)|业主|投资人|姓名|签字";
    private static final String PLACE_OR_ACCOUNT = "通讯地址|住所|住址|地址|开户行|(?<![商客租用])户名|账号|账户";
    /** 可能是人也可能是单位的，是单位名就留着。 */
    private static final String PARTY = "甲方代表|乙方代表|签约代表|法人|丙方|担保方|保证方|甲方|乙方|出租方|承租方|出租人|承租人|保证人|担保人|被保险人|投保人|受益人|持有人|持证人";
    private static final String GAP = "[ \\t\\u3000]*";
    /** 完整日期，合同与证照要靠它，不能跟着人名一起隐去。 */
    private static final String DATE = "(?:19|20)\\d{2}(?:" + GAP + "年|[-/.]\\d{1,2}[-/.]\\d)|[〇○零一二三四五六七八九]{4}年";
    private static final String NEXT_LABEL = "[ \\t\\u3000]+[\\u4e00-\\u9fff]{2,8}[:：]";
    /** 换到下一个逗号、分号、句号、换行、日期或下一个标签为止。 */
    private static final String VALUE = "(?:(?!" + PERSON + "|" + PLACE_OR_ACCOUNT + "|" + PARTY + "|" + DATE + "|" + NEXT_LABEL
            + "|\\.(?:\\s|$))[^,，;；。\\r\\n])+";
    private static final Pattern LABELED = Pattern.compile("(" + PERSON + "|" + PLACE_OR_ACCOUNT + ")(" + GAP + "[:：]?" + GAP + ")" + VALUE);
    /** 甲方、乙方后面（可带「（承租方）」这类括号）要有冒号或空白隔开才算写的是谁，免得「甲方应当……」这类条文被换掉。 */
    private static final Pattern PARTY_NAMED = Pattern.compile("(" + PARTY + ")((?:名称)?(?:[（(][^（）()\\r\\n]{1,20}[）)])?(?:" + GAP + "[:：]" + GAP
            + "|[ \\t\\u3000]+))(" + VALUE + ")");
    private static final Pattern ORGANIZATION = Pattern.compile("公司|店|中心|部|厂|行|社|院|馆|吧|餐厅|酒楼|会所|工作室");
    /** 「甲　方：」「姓　名：」中间为了对齐加的空格先收掉；后面要跟着冒号、空白或括号，免得把「餐饮业 主营」认成「业主」。 */
    private static final Pattern SPACED_LABEL = Pattern.compile("(?:" + (PERSON + "|通讯地址|住所|住址|地址|" + PARTY)
            .replaceAll("(?<=[\\u4e00-\\u9fff])(?=[\\u4e00-\\u9fff])", Matcher.quoteReplacement(GAP)) + ")(?=[ \\t\\u3000:：（(])");
    private static final Pattern FULL_WIDTH_DIGIT = Pattern.compile("[０-９]");
    private static final Pattern DASHED_PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)[-－](\\d{4})[-－](\\d{4})(?!\\d)");
    /** 菜单上「138 1380 2580」是几列价格，所以用空格分段的手机号只在全套档认。 */
    private static final Pattern SPACED_PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)[ \\t\\u3000](\\d{4})[ \\t\\u3000](\\d{4})(?!\\d)");
    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    private PrefillTextRedactor() {
    }

    /** 全套档：合同、证照这类带人名住址的文字用。 */
    public static String redact(String text) {
        String redacted = SPACED_PHONE.matcher(halfWidthDigits(text)).replaceAll("$1$2$3");
        redacted = SPACED_LABEL.matcher(redacted).replaceAll(label -> label.group().replaceAll(GAP, ""));
        redacted = LABELED.matcher(redacted).replaceAll("$1$2（已隐去）");
        redacted = PARTY_NAMED.matcher(redacted).replaceAll(named -> {
            // 证件号和括号里的话不算名字：「李四（身份证号：……）」「李四（系某某公司员工）」都是个人。
            String who = basic(named.group(3)).replaceAll("[（(][^）)]*[）)]?", "").strip();
            return Matcher.quoteReplacement(who.split("[ \\t\\u3000]", 2)[0].length() > 20 || ORGANIZATION.matcher(who).find() ? named.group()
                    : named.group(1) + named.group(2) + "（已隐去）");
        });
        return basic(redacted);
    }

    /** 基本档：只隐手机号、证件号、账号、邮箱。岗位职责、菜单、货品清单用——「负责人员排班」「签字笔」不是人名。 */
    public static String basic(String text) {
        return PiiTextRedactor.redactAndTruncate(DASHED_PHONE.matcher(halfWidthDigits(text)).replaceAll("$1$2$3"), Integer.MAX_VALUE).value()
                .replace("[PHONE_REDACTED]", "（已隐去手机号）").replace("[ID_REDACTED]", "（已隐去证件号）")
                .replace("[CARD_REDACTED]", "（已隐去账号）").replace("[EMAIL_REDACTED]", "（已隐去邮箱）")
                .replace("[SECRET_REDACTED]", "（已隐去）");
    }

    /** 号码和日期的规则只认半角数字；标点不动。 */
    private static String halfWidthDigits(String text) {
        return FULL_WIDTH_DIGIT.matcher(text).replaceAll(digit -> Normalizer.normalize(digit.group(), Normalizer.Form.NFKC));
    }

    /** 建议理由入库前的处理：没有中文字的换成「没有写清理由」，隐去个人信息，截到 30 字。 */
    public static String reason(String text) {
        return reason(text, PrefillTextRedactor::redact);
    }

    /** 同上，走基本档。 */
    public static String basicReason(String text) {
        return reason(text, PrefillTextRedactor::basic);
    }

    private static String reason(String text, UnaryOperator<String> tier) {
        if (text == null || !CJK.matcher(text).find()) {
            return NO_REASON;
        }
        String redacted = tier.apply(text.trim());
        return redacted.length() > REASON_MAX ? redacted.substring(0, REASON_MAX) : redacted;
    }
}
