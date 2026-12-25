package com.complex.platform.customer;

// 文件版本：V0.03

import com.complex.platform.common.api.ApiException;

/** 客人短信验证码端口。FS-016 起改 public：存酒转让/取酒核验当前持有人短信（inventory 域直接注入本端口）。 */
public interface CustomerOtpVerifier {
    void verify(String phone, String smsCode, String scene);

    default void requestCode(String phone, String scene) {
        throw ApiException.conflict("CUSTOMER_OTP_PROVIDER_UNAVAILABLE", "短信服务未配置，请联系管理员");
    }

    /** 第 1290 条：登录核码错回 401；其余场景本人或员工已经登录，回 401 会被前端当成登录失效送回登录页，回 409。 */
    static ApiException invalid(String scene) {
        String message = "短信验证码不正确或已过期";
        return CustomerService.LOGIN_OTP_SCENE.equals(scene) ? ApiException.unauthorized("CUSTOMER_OTP_INVALID", message)
                : ApiException.conflict("CUSTOMER_OTP_INVALID", message);
    }
}
