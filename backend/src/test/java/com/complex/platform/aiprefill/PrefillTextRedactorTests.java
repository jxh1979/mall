package com.complex.platform.aiprefill;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 第 888 条 888-R1（PGM:686 个人信息七项；PGM:287 界面全中文）：送本机模型前按标签隐去人名、住址、账户，占位一律中文。 */
class PrefillTextRedactorTests {

    @Test
    void operatorNameOnABusinessLicenceIsHidden() {
        String redacted = PrefillTextRedactor.redact("名称 星河便利店\n经营者 张三\n法定代表人：王五 类型：有限责任公司\n负责人李雷，成立日期 2020 年 1 月 1 日");
        assertThat(redacted).doesNotContain("张三", "王五", "李雷").contains("名称 星河便利店", "经营者 （已隐去）", "成立日期 2020 年 1 月 1 日");
    }

    @Test
    void addressIsHiddenButDatesOnTheSameLineStay() {
        String redacted = PrefillTextRedactor.redact("地址：某某路 1 号，租赁期自 2027 年 1 月 1 日至 2029 年 12 月 31 日。住所：某某街 2 号;备注:无");
        assertThat(redacted).doesNotContain("某某路", "某某街").contains("2027 年 1 月 1 日", "2029 年 12 月 31 日", "备注:无");
    }

    @Test
    void accountPhoneAndIdentityNumberAreHidden() {
        String redacted = PrefillTextRedactor.redact("开户行账号 1234567890；电话 13800000000；身份证 110101190001011234；邮箱 a@example.com");
        assertThat(redacted).doesNotContain("1234567890", "13800000000", "110101190001011234", "example")
                .contains("账号 （已隐去）", "（已隐去手机号）", "（已隐去证件号）", "（已隐去邮箱）");
    }

    @Test
    void partyCompanyNameStaysWhilePartyPersonIsHidden() {
        String redacted = PrefillTextRedactor.redact("甲方：某某商业管理有限公司\n乙方：李四\n甲方应当在每月 5 日前付款\n承租方：某某餐饮店");
        assertThat(redacted).doesNotContain("李四")
                .contains("甲方：某某商业管理有限公司", "乙方：（已隐去）", "甲方应当在每月 5 日前付款", "承租方：某某餐饮店");
    }

    @Test
    void placeholdersNeverShowEnglish() {
        String redacted = PrefillTextRedactor.redact("手机 13800000000 卡 6222000000000000 邮箱 a@example.com 密钥 sk_abcdefgh12345678 证 110101190001011234 经营者 张三");
        assertThat(redacted).doesNotContainPattern("[A-Za-z]");
    }

    @Test
    void reasonIsChineseShortAndRedacted() {
        assertThat(PrefillTextRedactor.reason("based on cost")).isEqualTo("没有写清理由");
        assertThat(PrefillTextRedactor.reason(null)).isEqualTo("没有写清理由");
        assertThat(PrefillTextRedactor.reason("比上一版高五分，联系人 张三")).isEqualTo("比上一版高五分，联系人 （已隐去）");
        assertThat(PrefillTextRedactor.reason("理".repeat(40))).hasSize(30);
    }
}
