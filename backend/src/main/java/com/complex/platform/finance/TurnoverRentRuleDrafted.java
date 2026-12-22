package com.complex.platform.finance;

// 文件版本：V0.01

/**
 * 第十八批 FS 段第 600 条（BSM:576；第十八批裁决 74）：营业额抽成规则草案已落库，提交人是最高权限本人；结算配置中心在同一事务里按同一条转正路径转正。
 * 放在 finance 包，免得财务反向依赖结算配置中心。
 */
public record TurnoverRentRuleDrafted(String ruleId) {
}
