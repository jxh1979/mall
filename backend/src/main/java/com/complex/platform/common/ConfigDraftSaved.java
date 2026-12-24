package com.complex.platform.common;

// 文件版本：V0.01

/**
 * 一份配置草案已落库（第 600 条营业额抽成规则；第 1136 条在业务页维护的钱数）：结算配置中心在同一事务里收到，提交人是最高权限本人的按同一条转正路径当场转正，
 * 其余人留草案等另一人复核。发的一方不判身份。configType 是转正端点用的配置类型。
 */
public record ConfigDraftSaved(String configType, String draftId) {
}
