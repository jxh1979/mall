package com.complex.platform.governance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 第 888 条 888-R7（PGM:532「AI 结果只作为“待人工确认建议”」）：模型从文字里抄回来的名称、日期、原句，对不上的不给建议。 */
class PartyNameMatcherTests {

    private static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final List<BusinessEntityRecord> COMPANIES = List.of(company("be1", "上海甲餐饮有限公司", "active"), company("be2", "上海乙餐饮有限公司", "active"),
            company("be3", "上海丙餐饮有限公司", "suspended"));
    private static final List<MerchantRecord> MERCHANTS = List.of(merchant("m1", "甲小馆", "be1", null), merchant("m2", "乙一店", "be9", "be2"),
            merchant("m3", "乙二店", "be2", null), merchant("m4", "上海甲餐饮有限公司旗舰店", null, null));

    /** 先比店名、再比绑定公司的全称，逐字相等（全半角、空白不计）；一家公司几家店的不替人挑，列出店名。 */
    @Test
    void merchantsMatchByShopNameThenByCompany() {
        assertThat(PartyNameMatcher.merchant(" 甲 小馆", MERCHANTS, COMPANIES)).isEqualTo(new PartyNameMatcher.Match("m1", null));
        assertThat(PartyNameMatcher.merchant("上海甲餐饮有限公司", MERCHANTS, COMPANIES).id()).isEqualTo("m1");
        assertThat(PartyNameMatcher.merchant("上海乙餐饮有限公司", MERCHANTS, COMPANIES))
                .isEqualTo(new PartyNameMatcher.Match(null, "对得上的不止一家，请自己选：乙一店、乙二店"));
        assertThat(PartyNameMatcher.merchant("甲餐饮", MERCHANTS, COMPANIES)).isEqualTo(new PartyNameMatcher.Match(null, "档案里没有：甲餐饮"));
    }

    @Test
    void companiesMustBeInUse() {
        assertThat(PartyNameMatcher.company("上海甲餐饮有限公司", COMPANIES).id()).isEqualTo("be1");
        assertThat(PartyNameMatcher.company("上海丙餐饮有限公司", COMPANIES)).isEqualTo(new PartyNameMatcher.Match(null, "这家公司现在不在用：上海丙餐饮有限公司"));
        assertThat(PartyNameMatcher.company("上海丁餐饮有限公司", COMPANIES).note()).isEqualTo("档案里没有：上海丁餐饮有限公司");
    }

    /** 只认原文写着的完整年月日：阿拉伯数字、全角、中文数字、点和横线都行；不存在的日子、只有年月的、算出来的不算。 */
    @Test
    void datesMustBeWrittenInFull() {
        assertThat(PartyNameMatcher.dates("自2026年1月1日起至 ２０２８ 年 12 月 31 日止")).containsExactly(LocalDate.of(2026, 1, 1), LocalDate.of(2028, 12, 31));
        assertThat(PartyNameMatcher.dates("二〇二六年十月二十五日、二零二七年三月十日、2020.01.01 2040-02-29"))
                .containsExactly(LocalDate.of(2026, 10, 25), LocalDate.of(2027, 3, 10), LocalDate.of(2020, 1, 1), LocalDate.of(2040, 2, 29));
        assertThat(PartyNameMatcher.dates("2028年2月30日，2026年3月，交付之日起三年")).isEmpty();
        assertThat(PartyNameMatcher.date("2026-01-01", "2026 年 1 月 1 日起生效")).isEqualTo("2026-01-01");
        assertThat(PartyNameMatcher.date("2026年1月1日", "2026 年 1 月 1 日起生效")).isEqualTo("2026-01-01");
        assertThat(PartyNameMatcher.date("2029-01-01", "交付之日起三年")).isNull();
        assertThat(PartyNameMatcher.date(null, "2026年1月1日")).isNull();
    }

    @Test
    void quotesMustBeInTheText() {
        assertThat(PartyNameMatcher.quoted("有效期 至：2028年", "有效期至:2028年12月")).isTrue();
        assertThat(PartyNameMatcher.quoted("有效期至2029年", "有效期至2028年")).isFalse();
        assertThat(PartyNameMatcher.quoted(" ", "有效期至2028年")).isFalse();
        assertThat(PartyNameMatcher.quoted(null, "有效期至2028年")).isFalse();
    }

    private static BusinessEntityRecord company(String id, String name, String status) {
        return new BusinessEntityRecord(id, name, "management_company", null, null, null, status, AT, AT);
    }

    private static MerchantRecord merchant(String id, String name, String operation, String contract) {
        return new MerchantRecord(id, name, "catering", operation, contract, null, null, null, null, null, null, null, null, null, null, "lease", "active", AT, AT);
    }
}
