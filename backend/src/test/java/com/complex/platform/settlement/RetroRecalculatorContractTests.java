package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R19 骨架（追-66 费用中文名）：注入全部已注册的追溯重算器，feeLabel 只许六个中文名、互不重复。
 * 其余几类接入时各自在这里叠加自己的断言。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
class RetroRecalculatorContractTests {

    private static final List<String> FEE_LABELS = List.of("卡座提成费率", "支付通路费", "第三方平台佣金", "门票综合服务费", "赠送权益预估成本", "内部结算价");

    @Autowired private List<SettlementConfigRetroRecalculator> recalculators;

    @Test
    void registeredFeeLabelsAreTheSixChineseNamesWithoutRepeats() {
        List<String> labels = recalculators.stream().map(SettlementConfigRetroRecalculator::feeLabel).toList();

        // 第十八批 DH 段第 395 条 E1P-R4：六类追溯重算器全部接入，feeLabel 恰为六个。
        assertThat(labels).containsExactlyInAnyOrderElementsOf(FEE_LABELS);
    }
}
