package com.complex.platform.aiprefill;

// 文件版本：V0.02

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

    /** 合同写「承租方（乙方）：」、保险单写「被保险人：」的也可能是个人；后面是公司或店的留着，要靠它对商户。 */
    @Test
    void partyInParenthesesAndInsurancePersonsAreHidden() {
        for (String label : new String[] {"承租方（乙方）：", "乙方（承租方）:", "承租人（以下简称乙方）： ", "连带保证人：", "被保险人：", "被保险人名称：", "投保人 ", "受益人：", "证书持有人："}) {
            assertThat(PrefillTextRedactor.redact(label + "李四，另见附件")).isEqualTo(label + "（已隐去），另见附件");
            assertThat(PrefillTextRedactor.redact(label + "某某餐饮有限公司")).isEqualTo(label + "某某餐饮有限公司");
        }
        assertThat(PrefillTextRedactor.redact("投保人：李四 被保险人：某某餐饮店")).isEqualTo("投保人：（已隐去） 被保险人：某某餐饮店");
        assertThat(PrefillTextRedactor.redact("甲方（出租方）应当在每月 5 日前付款")).isEqualTo("甲方（出租方）应当在每月 5 日前付款");
    }

    /** 姓名后面跟着证件号的，长短只看姓名那一截；单位名只看括号外面的字。 */
    @Test
    void partyNamesFollowedByIdentityNumbersAreHidden() {
        for (String person : new String[] {"承租方（乙方）：李小四（身份证号：110101190001011234）", "乙方：李小四 身份证 110101190001011234",
                "乙方：李小四　身份证 110101190001011234", "乙方：李小四身份证号码110101190001011234", "保证人：李小四（系某某餐饮有限公司员工）"}) {
            assertThat(PrefillTextRedactor.redact(person)).as(person).doesNotContain("李小四", "110101190001011234").contains("：（已隐去）");
        }
        String company = "乙方：某某（集团）有限公司（统一社会信用代码：91310000MA1K35XX0X）";
        assertThat(PrefillTextRedactor.redact(company)).isEqualTo(company);
    }

    /** 酒吧、餐厅这类店也是单位；「商户名称」「客户名称」不是银行户名。要靠它们对商户档案。 */
    @Test
    void shopNamesAreKept() {
        for (String shop : new String[] {"乙方（承租方）：夜色酒吧", "被保险人：夜色酒吧", "持证人：一号餐厅", "承租方（乙方）：黄浦区夜色酒吧（个体工商户）",
                "商户名称：夜色酒吧", "租户名称：夜色酒吧", "客户名称：某某餐饮有限公司"}) {
            assertThat(PrefillTextRedactor.redact(shop)).isEqualTo(shop);
        }
        assertThat(PrefillTextRedactor.redact("户名：李四")).isEqualTo("户名：（已隐去）");
        assertThat(PrefillTextRedactor.redact("开户名：李四")).isEqualTo("开户名：（已隐去）");
    }

    /** 法人、甲方代表、丙方这几种称呼，和为了对齐在字中间加空格的写法；只是带着这几个字的正文不动。 */
    @Test
    void otherLabelledPersonsAreHidden() {
        assertThat(PrefillTextRedactor.redact("法人：王大明")).isEqualTo("法人：（已隐去）");
        assertThat(PrefillTextRedactor.redact("甲方代表：王五　乙方代表：李四")).doesNotContain("王五", "李四");
        assertThat(PrefillTextRedactor.redact("丙方（担保人）：王五")).isEqualTo("丙方（担保人）：（已隐去）");
        assertThat(PrefillTextRedactor.redact("担保方：王五")).isEqualTo("担保方：（已隐去）");
        assertThat(PrefillTextRedactor.redact("乙　方：李四")).isEqualTo("乙方：（已隐去）");
        assertThat(PrefillTextRedactor.redact("姓　名　李四")).doesNotContain("李四");
        assertThat(PrefillTextRedactor.redact("住 所：某某路 1 号")).doesNotContain("某某路");
        assertThat(PrefillTextRedactor.redact("出 租 方：某某商业管理有限公司")).isEqualTo("出租方：某某商业管理有限公司");
        for (String plain : new String[] {"企业法人营业执照", "具有独立法人资格的公司", "经甲方代表确认后生效", "从事餐饮业 主营川菜", "总投资 人民币五百万元"}) {
            assertThat(PrefillTextRedactor.redact(plain)).isEqualTo(plain);
        }
    }

    /** 手机号分段写、用全角数字写的也隐去，全角日期留着；菜单上用空格隔开的几列价格不是手机号。 */
    @Test
    void segmentedAndFullWidthNumbersAreRecognised() {
        for (String phone : new String[] {"电话：138-0013-8000", "电话：１３８００１３８０００", "电话：１３８－００１３－８０００"}) {
            assertThat(PrefillTextRedactor.redact(phone)).isEqualTo("电话：（已隐去手机号）");
            assertThat(PrefillTextRedactor.basic(phone)).isEqualTo("电话：（已隐去手机号）");
        }
        assertThat(PrefillTextRedactor.redact("联系电话：138 0013 8000")).isEqualTo("联系电话：（已隐去手机号）");
        assertThat(PrefillTextRedactor.redact("身份证号：１１０１０１１９０００１０１１２３４")).isEqualTo("身份证号：（已隐去证件号）");
        assertThat(PrefillTextRedactor.redact("经双方签字盖章后自２０２６年１月１日起生效")).contains("2026年1月1日起生效");
        assertThat(PrefillTextRedactor.basic("百威 138 1380 2580")).isEqualTo("百威 138 1380 2580");
    }

    @Test
    void placeholdersNeverShowEnglish() {
        String redacted = PrefillTextRedactor.redact("手机 13800000000 卡 6222000000000000 邮箱 a@example.com 密钥 sk_abcdefgh12345678 证 110101190001011234 经营者 张三");
        assertThat(redacted).doesNotContainPattern("[A-Za-z]");
    }

    /** 888-R9：岗位职责、货品清单走基本档，「负责人员排班」「签字笔」不是人名；手机号照样隐去。 */
    @Test
    void basicTierKeepsOrdinaryWords() {
        assertThat(PrefillTextRedactor.basic("负责人员排班、账号管理，电话 13800000000")).isEqualTo("负责人员排班、账号管理，电话 （已隐去手机号）");
        assertThat(PrefillTextRedactor.basic("签字笔 黑色 0.5")).isEqualTo("签字笔 黑色 0.5");
        assertThat(PrefillTextRedactor.basicReason("负责人员排班要用，13800000000")).isEqualTo("负责人员排班要用，（已隐去手机号）");
        assertThat(PrefillTextRedactor.basicReason("no chinese")).isEqualTo("没有写清理由");
    }

    /** 888-R9：全套档隐到日期、下一个标签为止，合同与证照要用的日期、公司全称都留下。 */
    @Test
    void labelsStopAtDatesAndTheNextLabel() {
        assertThat(PrefillTextRedactor.redact("经双方授权代表签字并加盖公章后自2026年1月1日起生效")).contains("2026年1月1日起生效");
        assertThat(PrefillTextRedactor.redact("业主应于2026年3月1日前将铺位交付乙方")).contains("2026年3月1日前将铺位交付乙方");
        assertThat(PrefillTextRedactor.redact("经营者名称：上海某某餐饮有限公司")).isEqualTo("经营者名称：上海某某餐饮有限公司");
        assertThat(PrefillTextRedactor.redact("法定代表人：张三 营业期限：2020年1月1日至2040年1月1日")).doesNotContain("张三")
                .contains("营业期限：2020年1月1日至2040年1月1日");
        assertThat(PrefillTextRedactor.redact("法定代表人：张三 二〇二六年一月一日签")).doesNotContain("张三").contains("二〇二六年一月一日");
        assertThat(PrefillTextRedactor.redact("负责人 李四 2026-01-01 签")).doesNotContain("李四").contains("2026-01-01");
        assertThat(PrefillTextRedactor.redact("经营者：张三 经营场所：上海市某路1号")).doesNotContain("张三");
    }

    @Test
    void reasonIsChineseShortAndRedacted() {
        assertThat(PrefillTextRedactor.reason("based on cost")).isEqualTo("没有写清理由");
        assertThat(PrefillTextRedactor.reason(null)).isEqualTo("没有写清理由");
        assertThat(PrefillTextRedactor.reason("比上一版高五分，联系人 张三")).isEqualTo("比上一版高五分，联系人 （已隐去）");
        assertThat(PrefillTextRedactor.reason("理".repeat(40))).hasSize(30);
    }
}
