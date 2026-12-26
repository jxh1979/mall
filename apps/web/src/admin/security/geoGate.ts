// 文件版本：V0.05
// 第十八批 N 段第 123 条 123-R3（BSM:1631「核销、收款、退款、放行等敏感操作，操作设备定位落在该项目综合体授权范围之外时一律拒绝并留痕」）：
// 商户手机应用里现场动作取当下位置；网页端不查位置（BSM:1877）。
// 只在动作那一刻取一次位置，不轮询、不做轨迹（平台治理 PRD §15.3）。

export type GeoPosition = { latitude: number; longitude: number };

// 与后端定位闸（SensitiveLocationGuard）同一份现场动作闭集 13 条（第十八批裁决 31：财务中心后台办理不查位置；第十八批 Q 段第 151 条删去按人数登记的 check-in-guest；
// 第十八批 CT 段 424-R4 加柜台开卡充值；第十八批 ED 段第 641 条加确认已退现金定金），只认 POST。
const SENSITIVE_OPERATION_PATHS = [
  /^\/api\/v1\/ticketing\/verifications$/,
  /^\/api\/v1\/vouchers\/redemptions$/,
  /^\/api\/v1\/amusement\/verifications$/,
  /^\/api\/v1\/amusement\/entitlement-sessions\/[^/]+\/claim$/,
  /^\/api\/v1\/bar\/reservations\/[^/]+\/invitation\/entry-verify$/,
  /^\/api\/v1\/parking\/manual-releases$/,
  /^\/api\/v1\/services\/orders\/[^/]+\/mark-paid$/,
  /^\/api\/v1\/bar\/bills\/[^/]+\/settle$/,
  /^\/api\/v1\/ticketing\/orders\/[^/]+\/confirm-payment$/,
  /^\/api\/v1\/bar\/reservations\/[^/]+\/pay-deposit$/,
  /^\/api\/v1\/loyalty\/stored-value\/[^/]+\/counter-refund$/,
  /^\/api\/v1\/loyalty\/stored-value\/counter-topup$/,
  /^\/api\/v1\/bar\/reservations\/[^/]+\/deposit-cash-refund\/confirm$/,
];

export function isSensitiveOperation(method: string, path: string): boolean {
  const bare = path.split("?")[0]!;
  return method === "POST" && SENSITIVE_OPERATION_PATHS.some((pattern) => pattern.test(bare));
}

/** 当下位置（WGS-84 十进制度）；取不到返回 null，请求照常发出、由后端拒绝并给中文提示。 */
export function currentPosition(): Promise<GeoPosition | null> {
  if (typeof navigator === "undefined" || !navigator.geolocation) return Promise.resolve(null);
  return new Promise((resolve) => {
    navigator.geolocation.getCurrentPosition(
      ({ coords }) => resolve({ latitude: coords.latitude, longitude: coords.longitude }),
      () => resolve(null),
      { enableHighAccuracy: true, timeout: 10_000, maximumAge: 0 },
    );
  });
}
