package com.complex.platform.common;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.api.ApiException;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 第 1100 条 1100-R1：缺下限或上限、不满足「最小边界≤下限≤取值≤上限≤最大边界」一律拒绝（BSM:521）。 */
class ParameterBoundsTests {

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "缺下限, , 600, 900",
            "缺上限, 300, 600, ",
            "缺取值, 300, , 900",
            "下限低于最小边界, -1, 600, 900",
            "取值低于下限, 700, 600, 900",
            "取值高于上限, 300, 600, 500",
            "上限高于最大边界, 300, 600, 10001"
    })
    void rejectsMissingOrOutOfBounds(String what, Integer min, Integer value, Integer max) {
        assertThatThrownBy(() -> ParameterBounds.require("税率（万分比）", 0, min, value, max, 10000)).as(what)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status() + " " + e.code()).isEqualTo("400 BAD_REQUEST VALIDATION_FAILED"))
                .hasMessage("税率（万分比）、下限、上限须同时填写，满足 0 ≤ 下限 ≤ 取值 ≤ 上限 ≤ 10000");
    }

    /** 四处边界都相等照样放行；整数、长整数和定点小数混着传，按数值比，不看小数位数。 */
    @Test
    void acceptsEveryBoundaryBeingEqual() {
        assertThatCode(() -> ParameterBounds.require("提前天数（天）", 3, 3L, new BigDecimal("3.00"), 3, 3L)).doesNotThrowAnyException();
    }

    @Test
    void emptyEdgesLeaveThatSideOpen() {
        assertThatCode(() -> ParameterBounds.require("加减金额（分）", null, new BigDecimal("-5000"), -1000L, BigDecimal.ZERO, null))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> ParameterBounds.require("加减金额（分）", null, -5000, -6000, 0, null))
                .hasMessage("加减金额（分）、下限、上限须同时填写，满足 下限 ≤ 取值 ≤ 上限");
    }
}
