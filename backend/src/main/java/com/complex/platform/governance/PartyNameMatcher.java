package com.complex.platform.governance;

// 文件版本：V0.01

import com.complex.platform.aiprefill.PrefillScene;
import com.complex.platform.aiprefill.PrefillTextRedactor;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 第 888 条 888-R7（PGM:532「对合同文本……证照/保险材料中的关键日期、责任主体……给出提示」「AI 结果只作为“待人工确认建议”」）：
 * 合同起草、证照录入的 AI 预填核模型抄回来的名称、日期和原句，对不上的不给建议。
 */
public final class PartyNameMatcher {

    private static final String DIGITS = "〇一二三四五六七八九";
    private static final String DAY_OR_MONTH = "(\\d{1,2}|[一二三四五六七八九十]{1,3})";
    /** 完整的年月日，阿拉伯数字和中文数字都认。 */
    private static final Pattern DATE = Pattern.compile("(?<!\\d)((?:19|20)\\d{2}|[〇○零一二三四五六七八九]{4})\\s*(?:年|[-/.])\\s*"
            + DAY_OR_MONTH + "\\s*(?:月|[-/.])\\s*" + DAY_OR_MONTH + "(?!\\d)");

    /** 对上的编号；没有对上、或对上不止一家时为空，note 写给人看。 */
    public record Match(String id, String note) {
    }

    private PartyNameMatcher() {
    }

    /** 先逐字比店名，再比它绑定的三个公司的全称（执照上写的是公司）；不替人在几家店里挑。 */
    public static Match merchant(String name, List<MerchantRecord> merchants, List<BusinessEntityRecord> companies) {
        List<MerchantRecord> found = merchants.stream().filter(one -> same(name, one.merchantName())).toList();
        if (found.isEmpty()) {
            Set<String> ids = companies.stream().filter(one -> same(name, one.entityName())).map(BusinessEntityRecord::id).collect(Collectors.toSet());
            found = merchants.stream().filter(one -> ids.contains(one.businessEntityId()) || ids.contains(one.contractEntityId())
                    || ids.contains(one.settlementEntityId())).toList();
        }
        Map<String, String> names = new LinkedHashMap<>();
        found.forEach(one -> names.put(one.id(), one.merchantName()));
        return pick(name, names);
    }

    /** 只给在用的公司，不在用的不能新签（775-R4）。 */
    public static Match company(String name, List<BusinessEntityRecord> companies) {
        List<BusinessEntityRecord> found = companies.stream().filter(one -> same(name, one.entityName())).toList();
        Map<String, String> inUse = new LinkedHashMap<>();
        found.stream().filter(one -> "active".equals(one.status())).forEach(one -> inUse.put(one.id(), one.entityName()));
        return !found.isEmpty() && inUse.isEmpty() ? new Match(null, "这家公司现在不在用：" + found.getFirst().entityName()) : pick(name, inUse);
    }

    /** 文字里写着的完整日期；2 月 30 日这类不存在的不算。 */
    public static Set<LocalDate> dates(String text) {
        Set<LocalDate> dates = new LinkedHashSet<>();
        Matcher found = DATE.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC));
        while (found.find()) {
            try {
                dates.add(LocalDate.of(number(found.group(1)), number(found.group(2)), number(found.group(3))));
            } catch (DateTimeException notReal) {
                continue;
            }
        }
        return dates;
    }

    /** 模型给的日期须就是原文写着的那个完整日期（「交付之日起三年」算出来的不算），返回年-月-日，不是返回空。 */
    public static String date(String given, String source) {
        Set<LocalDate> date = given == null ? Set.of() : dates(given);
        return date.size() == 1 && dates(source).containsAll(date) ? date.iterator().next().toString() : null;
    }

    /** 模型抄回来的原句真在原文里，空白和全半角不计。 */
    public static boolean quoted(String quote, String source) {
        return quote != null && !quote.isBlank() && PrefillScene.plain(source).contains(PrefillScene.plain(quote));
    }

    private static Match pick(String name, Map<String, String> found) {
        if (found.size() == 1) {
            return new Match(found.keySet().iterator().next(), null);
        }
        return new Match(null, found.isEmpty() ? "档案里没有：" + PrefillTextRedactor.redact(name)
                : "对得上的不止一家，请自己选：" + String.join("、", found.values()));
    }

    private static boolean same(String a, String b) {
        return b != null && PrefillScene.plain(a).equals(PrefillScene.plain(b));
    }

    private static int number(String text) {
        if (text.charAt(0) <= '9') {
            return Integer.parseInt(text);
        }
        int ten = text.indexOf('十');
        if (ten < 0) {
            return text.chars().reduce(0, (sum, one) -> sum * 10 + digit(one));
        }
        return (ten == 0 ? 1 : digit(text.charAt(0))) * 10 + (ten == text.length() - 1 ? 0 : digit(text.charAt(ten + 1)));
    }

    private static int digit(int one) {
        return Math.max(0, DIGITS.indexOf(one));
    }
}
