// 文件版本：V0.04
import { describe, expect, it } from "vitest";
import { apiErrorFromResponse, formatApiErrorDetail } from "./apiError";

function msgFor(status: number, body: Record<string, unknown>, method = "POST"): string {
  return apiErrorFromResponse("/api/v1/x", status, JSON.stringify(body), method).message;
}

describe("apiError translate — 字段级报错", () => {
  it("PARAM_INVALID 单字段 required 精确到字段中文", () => {
    const m = msgFor(400, { code: "PARAM_INVALID", message: "merchant_name is required" });
    expect(m).toContain("商户名称");
    expect(m).toContain("未填写");
    expect(m).not.toContain("提交内容有误，请检查");
  });

  it("字段 invalid → 格式不正确", () => {
    const m = msgFor(400, { code: "PARAM_INVALID", message: "commission_mode is invalid" });
    expect(m).toContain("分成方式");
    expect(m).toContain("格式不正确");
  });

  it("VALIDATION_FAILED 多字段逐段翻译", () => {
    const m = msgFor(400, {
      code: "PARAM_INVALID",
      detail_code: "VALIDATION_FAILED",
      message: "merchant_id: must not be null; name: must not be blank",
    });
    expect(m).toContain("商户");
    expect(m).toContain("名称");
    expect(m).toContain("未填写");
  });

  it("字典缺失字段降级显示原文，不再丢信息", () => {
    const m = msgFor(400, { code: "PARAM_INVALID", message: "zzz_unknown_field is required" });
    expect(m).toContain("zzz_unknown_field");
    expect(m).toContain("未填写");
  });

  it("idempotency_key 类机读键映射为用户话术", () => {
    const m = msgFor(400, { code: "PARAM_INVALID", message: "idempotency_key is required" });
    expect(m).not.toContain("idempotency");
    expect(m).toContain("重复提交");
  });

  it("CONTRACT_SCOPE_VIOLATION（合同经营范围越界）透传中文业务话术", () => {
    // 酒吧 POS/后台下单越界：后端 409 + 中文消息 → err.message 直接是业务语言（62 页 err.message 渲染点自动受益）。
    const err = apiErrorFromResponse("/api/v1/bar/orders", 409, JSON.stringify({
      code: "STATE_CONFLICT",
      detail_code: "CONTRACT_SCOPE_VIOLATION",
      message: "超出合同经营范围：品类「烈酒」不在本商户合同约定的经营范围内，禁止销售",
    }), "POST");
    expect(err.detailCode).toBe("CONTRACT_SCOPE_VIOLATION");
    expect(err.message).toContain("超出合同经营范围");
    expect(err.message).toContain("烈酒");
    expect(err.message).not.toMatch(/[A-Za-z_]{4,}/);
  });

  // 第 1214 条：客人故障当天到场登记被拒，原因原样给客人看。
  it("到场登记被拒的原因原样显示，不套「无权」「操作冲突」", () => {
    expect(msgFor(403, { code: "FORBIDDEN", detail_code: "CUSTOMER_LOCATION_REQUIRED", message: "没有取到手机定位，请打开定位权限后再登记" }))
      .toBe("没有取到手机定位，请打开定位权限后再登记");
    expect(msgFor(403, { code: "FORBIDDEN", detail_code: "CUSTOMER_LOCATION_OUT_OF_RANGE", message: "您现在不在综合体范围内，请到现场后再登记" }))
      .toBe("您现在不在综合体范围内，请到现场后再登记");
    expect(msgFor(409, { code: "STATE_CONFLICT", detail_code: "PARK_FAULT_ARRIVAL_RANGE_MISSING", message: "本综合体还没设置定位范围，暂时不能登记，请找现场工作人员" }))
      .toBe("本综合体还没设置定位范围，暂时不能登记，请找现场工作人员");
    expect(msgFor(409, { code: "STATE_CONFLICT", detail_code: "PARK_FAULT_ARRIVAL_NOT_ELIGIBLE", message: "今天已经入园，不用登记" })).toBe("今天已经入园，不用登记");
  });

  it("409 STATE_CONFLICT → 操作冲突（区别于读取失败）", () => {
    const m = msgFor(409, { code: "STATE_CONFLICT", message: "已被占用" });
    expect(m).toContain("操作冲突");
    expect(m).toContain("已被占用");
    expect(m).not.toContain("读取");
  });

  it("IDEMPOTENCY_CONFLICT → 请勿重复提交类", () => {
    const m = msgFor(409, {
      code: "IDEMPOTENCY_CONFLICT",
      detail_code: "IDEMPOTENCY_CONFLICT",
      message: "idempotency_key was already used with a different request",
    });
    expect(m).toContain("重复");
    expect(m).not.toContain("idempotency");
  });

  it("500 保持服务不可用（技术详情走 detail）", () => {
    expect(msgFor(500, { code: "INTERNAL_ERROR", message: "boom" })).toContain("服务暂时不可用");
  });

  it("INVALID_CREDENTIALS 保持不变", () => {
    const m = msgFor(401, { code: "UNAUTHORIZED", detail_code: "INVALID_CREDENTIALS", message: "bad" });
    expect(m).toBe("账号或密码不正确");
  });

  // 第十八批 ES 段第 750 条（PGM:868、PGM:869）：钥匙没通过要说清原因，不能说成登录过期或没有权限；别的 401、403 照旧。
  it("最高权限钥匙没通过：原样显示后端中文提示", () => {
    expect(msgFor(401, { code: "UNAUTHORIZED", detail_code: "MASTER_SIGNATURE_INVALID", message: "这不是当前有效的授权 U 盘" })).toBe("这不是当前有效的授权 U 盘");
    expect(msgFor(403, { code: "FORBIDDEN", detail_code: "MASTER_AUTHORITY_DISABLED", message: "主授权尚未配置" })).toBe("主授权尚未配置");
    for (const code of ["MASTER_KEY_NOT_ON_SERVER", "MASTER_KEY_NEW_USB_NOT_READY", "MASTER_KEY_SERVER_USB_FAILED",
      "MASTER_KEY_CHANGE_CONFLICT", "MASTER_KEY_CHANGE_NOT_READY", "MASTER_KEY_ALREADY_USED"]) {
      expect(msgFor(409, { code: "STATE_CONFLICT", detail_code: code, message: "服务器上没有插盘" })).toBe("服务器上没有插盘");
    }
    expect(msgFor(403, { code: "FORBIDDEN", detail_code: "MASTER_AUTHORITY_REQUIRED", message: "只有最高权限能撤销转坏账" })).toBe("当前账号无权进行此操作");
  });

  it("GET 读取失败与提交错误区分：404 读取语义", () => {
    expect(msgFor(404, { code: "NOT_FOUND", message: "x" }, "GET")).toContain("不存在");
  });
});

// 第 193 条 193-R2（PGM:287「可以不用中文的只有四样，没有第五样：单据号、设备编号、二维码内容、系统内部标识符」）：
// 技术详情折叠块只留状态码；接口路径、request_id、原始报文不上屏。
describe("formatApiErrorDetail — 技术详情只留状态码", () => {
  it("界面文本只有状态码，不含接口路径、request_id、原始报文", () => {
    const raw = JSON.stringify({ code: "STATE_CONFLICT", message: "已被占用", request_id: "req-1" });
    expect(formatApiErrorDetail(apiErrorFromResponse("/api/v1/bar/orders", 409, raw, "POST"))).toBe("状态码 409");
    expect(formatApiErrorDetail(apiErrorFromResponse("/api/v1/x", 502, "<html>Bad Gateway</html>", "GET"))).toBe("状态码 502");
  });

  it("非 ApiError 不给技术详情", () => {
    expect(formatApiErrorDetail(new Error("x"))).toBeNull();
  });
});
