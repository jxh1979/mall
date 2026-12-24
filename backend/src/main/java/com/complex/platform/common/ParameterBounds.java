package com.complex.platform.common;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import java.math.BigDecimal;

/** 第 1100 条 1100-R1（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」；规矩 112）：数值连同上下限一起核。 */
public final class ParameterBounds {

    private ParameterBounds() {
    }

    /** name 写中文参数名带单位，会直接显示给填写的人；floor、ceiling 传空表示这一头不设边界。 */
    public static void require(String name, Number floor, Number min, Number value, Number max, Number ceiling) {
        if (min == null || value == null || max == null || above(floor, min) || above(min, value) || above(value, max) || above(max, ceiling)) {
            throw ApiException.badRequest("VALIDATION_FAILED", name + "、下限、上限须同时填写，满足 " + (floor == null ? "" : floor + " ≤ ")
                    + "下限 ≤ 取值 ≤ 上限" + (ceiling == null ? "" : " ≤ " + ceiling));
        }
    }

    private static boolean above(Number low, Number high) {
        return low != null && high != null && new BigDecimal(low.toString()).compareTo(new BigDecimal(high.toString())) > 0;
    }
}
