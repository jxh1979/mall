// 文件版本：V0.10
import { describe, it, expect } from "vitest";
import { formatBusinessStatus } from "./statusLabels";

describe("formatBusinessStatus 新增枚举域中文化", () => {
  it("工单类型/优先级/巡检类型翻中文", () => {
    expect(formatBusinessStatus("repair")).toBe("报修");
    expect(formatBusinessStatus("rectification")).toBe("整改");
    expect(formatBusinessStatus("critical")).toBe("紧急");
    expect(formatBusinessStatus("security")).toBe("安防");
    expect(formatBusinessStatus("environment")).toBe("环境");
  });

  it("风险预警/主管复核/售票渠道翻中文", () => {
    expect(formatBusinessStatus("staff_behavior")).toBe("员工行为");
    expect(formatBusinessStatus("suspicious")).toBe("可疑");
    // 第十八批 AH 段 218-R1：高频出入场预警类型（统一风控预警队列 alert_type）。
    expect(formatBusinessStatus("ticket.frequent_entry")).toBe("高频出入场");
    // 第十八批 BC 段 369-R2（BSM:1657「同一手机号短期内注销＋注册超过阈值」）：同号注销注册超限预警类型（统一风控预警队列 alert_type）。
    expect(formatBusinessStatus("customer.churn")).toBe("同一手机号注销注册超限");
    expect(formatBusinessStatus("contract_violation")).toBe("合同违规");
    expect(formatBusinessStatus("web")).toBe("网页端");
    expect(formatBusinessStatus("miniapp")).toBe("小程序");
    expect(formatBusinessStatus("channel")).toBe("第三方渠道");
    // 第十八批 AT 段 336-R1（PGM:287「界面全中文」）：后台渠道，同后端复核单摘要 CHANNEL_NAMES。
    expect(formatBusinessStatus("admin")).toBe("后台");
  });

  it("我的订单来源渠道翻中文（官方手机应用、一体机与第三方团购）", () => {
    expect(formatBusinessStatus("app")).toBe("官方手机应用");
    expect(formatBusinessStatus("kiosk")).toBe("售票一体机");
    expect(formatBusinessStatus("meituan")).toBe("美团");
    expect(formatBusinessStatus("dianping")).toBe("大众点评");
    expect(formatBusinessStatus("douyin")).toBe("抖音");
    expect(formatBusinessStatus("koubei")).toBe("口碑");
    expect(formatBusinessStatus("eleme")).toBe("饿了么");
  });

  it("授权申请类型/审计结果/巡检异常模式翻中文", () => {
    expect(formatBusinessStatus("temporary_permission")).toBe("临时权限");
    expect(formatBusinessStatus("success")).toBe("成功");
    expect(formatBusinessStatus("failure")).toBe("失败");
    // 第十八批 CG 段第 410 条：巡检异常模式显示名按 PGM:846 原词。
    expect(formatBusinessStatus("light")).toBe("轻记录/重转整改工单分级");
    expect(formatBusinessStatus("to_work_order")).toBe("全部转整改工单");
    expect(formatBusinessStatus("abnormal")).toBe("异常");
  });

  it("未知码原样兜底，空值给占位符", () => {
    expect(formatBusinessStatus("some_unmapped_code")).toBe("some_unmapped_code");
    expect(formatBusinessStatus(null)).toBe("—");
    expect(formatBusinessStatus(undefined)).toBe("—");
  });
});

describe("formatBusinessStatus KPI前置批全局补充", () => {
  it("商户类型/合作形式翻中文", () => {
    expect(formatBusinessStatus("tenant")).toBe("租赁商户");
    expect(formatBusinessStatus("retail")).toBe("零售");
    expect(formatBusinessStatus("catering")).toBe("餐饮");
    expect(formatBusinessStatus("entertainment")).toBe("娱乐");
    expect(formatBusinessStatus("service")).toBe("服务");
    expect(formatBusinessStatus("fixed_rent")).toBe("固定租金");
    expect(formatBusinessStatus("revenue_share")).toBe("收入分成");
    expect(formatBusinessStatus("fixed_rent_plus_commission")).toBe("固定租金+抽成");
  });

  it("业务域/统计口径/权益类型翻中文", () => {
    expect(formatBusinessStatus("ticket")).toBe("票务");
    expect(formatBusinessStatus("bar")).toBe("酒吧");
    expect(formatBusinessStatus("amusement")).toBe("游乐");
    expect(formatBusinessStatus("finance")).toBe("财务");
    expect(formatBusinessStatus("all")).toBe("全部");
    expect(formatBusinessStatus("platform")).toBe("平台");
    expect(formatBusinessStatus("project")).toBe("项目");
    expect(formatBusinessStatus("entry")).toBe("入场"); // 第 429 条：ENUM:36 权益类型「入场、游乐……」
    expect(formatBusinessStatus("gift_drink")).toBe("赠饮");
  });

  it("游乐 KPI 标签用词翻中文", () => {
    expect(formatBusinessStatus("bookings")).toBe("预约");
    expect(formatBusinessStatus("sessions")).toBe("场次");
    expect(formatBusinessStatus("capacity")).toBe("容量");
    expect(formatBusinessStatus("locked")).toBe("已锁定");
    expect(formatBusinessStatus("not_issued")).toBe("未出票");
  });

  it("工单/巡检/能耗/对账流转翻中文", () => {
    expect(formatBusinessStatus("pending_review")).toBe("待复核");
    expect(formatBusinessStatus("pending_acceptance")).toBe("待验收");
    expect(formatBusinessStatus("overtime")).toBe("已超时");
    expect(formatBusinessStatus("rectifying")).toBe("整改中");
    expect(formatBusinessStatus("rechecked")).toBe("已复查");
    expect(formatBusinessStatus("recorded")).toBe("已记录");
    expect(formatBusinessStatus("reviewed")).toBe("已复核");
    expect(formatBusinessStatus("submitted")).toBe("已提交");
    expect(formatBusinessStatus("overdue")).toBe("已逾期");
    expect(formatBusinessStatus("processed")).toBe("已处理");
    expect(formatBusinessStatus("matched")).toBe("已匹配");
    expect(formatBusinessStatus("ignored")).toBe("已忽略");
  });

  it("集成适配器/退款规则/支付渠道翻中文", () => {
    expect(formatBusinessStatus("payment")).toBe("支付");
    expect(formatBusinessStatus("ticket_channel")).toBe("票务渠道");
    expect(formatBusinessStatus("wecom")).toBe("企业微信");
    expect(formatBusinessStatus("not_ready")).toBe("未就绪");
    expect(formatBusinessStatus("expired_unused")).toBe("到期未用");
    expect(formatBusinessStatus("unused")).toBe("未使用");
    expect(formatBusinessStatus("cash")).toBe("现金");
    expect(formatBusinessStatus("pos")).toBe("POS刷卡");
  });

  it("后台结果区会出现的后端状态码翻中文（OBS-14-02 复核：迁移里 status 类列的闭集取值）", () => {
    expect(formatBusinessStatus("delivered")).toBe("已送达");
    expect(formatBusinessStatus("calculated")).toBe("已计算");
    expect(formatBusinessStatus("awaiting_takeover")).toBe("待明确接手");
    expect(formatBusinessStatus("pending_identity_review")).toBe("待身份复核");
  });

  it("酒吧账单退款状态翻中文（第十六批第 16 条，ENUM「账单状态」部分退款、已退款）", () => {
    expect(formatBusinessStatus("partial_refunded")).toBe("部分退款");
    expect(formatBusinessStatus("refunded")).toBe("已退款");
  });

  it("订台定金状态「免收（员工代订）」翻中文（第十八批 C 段第 15 条，ENUM 第 103 行）", () => {
    expect(formatBusinessStatus("staff_waived")).toBe("免收（员工代订）");
  });

  it("多义词不进全局表：保持既有值或原样兜底", () => {
    // 既有键含义不被覆盖
    expect(formatBusinessStatus("reserved")).toBe("已预订");
    expect(formatBusinessStatus("suspended")).toBe("已封禁");
    expect(formatBusinessStatus("merchant")).toBe("商户员工");
    expect(formatBusinessStatus("created")).toBe("已创建");
    // 多义词未入表，原样返回（页级各自处理）
    expect(formatBusinessStatus("accepted")).toBe("accepted");
    expect(formatBusinessStatus("manual")).toBe("manual");
    // 未知值兜底回归
    expect(formatBusinessStatus("totally_unknown_code")).toBe("totally_unknown_code");
    expect(formatBusinessStatus("")).toBe("—");
  });

  // 第十八批 Y 段第 181 条 181-R1（ENUM:191「差异处理状态 待识别、待处理、待复核、已关闭」）。
  it("财务对账差异四态翻中文", () => {
    expect(formatBusinessStatus("pending_identification")).toBe("待识别");
    expect(formatBusinessStatus("pending_handling")).toBe("待处理");
    expect(formatBusinessStatus("pending_review")).toBe("待复核");
    expect(formatBusinessStatus("closed")).toBe("已关闭");
  });
});
