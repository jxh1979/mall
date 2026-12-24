package com.complex.platform.gate;

// 文件版本：V0.01

/** 第 1137 条：受闸动作的请求自己写明要办什么，被准入闸拦下送审时记作复核单的原因，主管据此审批。没实现的动作原因照旧为空。 */
public interface ReviewNoted {

    /** 一句中文说明；说不出来时为空。 */
    String reviewNote();
}
