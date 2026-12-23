// 文件版本：V0.01
import React from "react";
import type { LoginResponse } from "../AdminApp";
import { ApiError } from "../../shared/apiError";
import { AdminApi } from "../client/adminClient";
import { FaceConsentPhoto } from "./FaceConsentPhoto";
import { MasterKeySource, type ReadMasterKey } from "./MasterKeySource";

/** 恢复被冻结的原因，与办理记录表共用。 */
export const FROZEN_REASONS: Record<string, string> = {
  holder_not_registered: "系统里没有预留登记",
  face_channel_unavailable: "预留人脸核验还没有接通",
  sms_not_delivered: "预留手机号短信没有发出去",
  sms_code_rejected: "短信验证码不正确或已过期",
  face_rejected: "现场人脸与预留人脸没有核对通过",
};

/** 提交后没收到明确结果的换成 noResult，后端明确拒绝的原样显示。换钥匙的用默认这句：新钥匙可能已经启用，不能说旧钥匙仍有效。 */
export function changeFailure(error: unknown, noResult = "没有收到结果，新钥匙可能已经启用。请先用新 U 盘登录，登不进再用旧 U 盘登录"): unknown {
  return error instanceof ApiError && error.detail.status < 500 ? error : new Error(noResult);
}

type Recovery = { id: string; status: "verifying" | "authorized" | "activated" | "frozen"; frozenReason?: string | null; verifyCode?: string | null };

/**
 * 登录页上的最高权限入口（第十八批 ES 段第 750 条 750-R1、第 751 条 751-R2）。
 * 插盘登录：BSM:1967「破窗登录（应急直接登录）……要插入授权 U 盘才能进行」，PGM:869「走「破窗」应急通道恢复进入系统」。
 * 钥匙丢了或坏了：PGM:868 预留登记的本人过短信与人脸两项才能继续，任一项不过即冻结本次，不设其他办法。
 */
export function MasterKeyAccessPanel({ onLogin }: { onLogin: (response: LoginResponse) => void }) {
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const [condition, setCondition] = React.useState("lost");
  const [recovery, setRecovery] = React.useState<Recovery | null>(null);
  const [smsCode, setSmsCode] = React.useState("");
  const [photo, setPhoto] = React.useState<string | null>(null);

  async function run(action: () => Promise<void>) {
    setBusy(true);
    setError(null);
    try {
      await action();
    } catch (requestError) {
      setError(requestError instanceof Error ? requestError.message : "最高权限插盘登录失败");
    } finally {
      setBusy(false);
    }
  }

  const login = (readKey: ReadMasterKey) => run(async () => {
    const sign = await readKey();
    const { challenge } = await new AdminApi().post<{ challenge: string }>("/api/v1/auth/master/challenge");
    onLogin(await new AdminApi().post<LoginResponse>("/api/v1/auth/master/login", { challenge, signature: await sign?.(challenge) }));
  });
  const recover = (step: string, body: Record<string, unknown>) =>
    new AdminApi().post<Recovery>(`/api/v1/auth/master/recoveries${step}`, body).then(setRecovery);
  const start = () => run(async () => {
    await recover("", { oldKeyCondition: condition });
    setSmsCode("");
  });

  return (
    <section className="admin-auth-panel" data-testid="master-key-access">
      {error ? <div className="admin-inline-error" role="alert" data-testid="master-key-error">{error}</div> : null}
      <MasterKeySource label="最高权限插盘登录" disabled={busy} onReady={(readKey) => void login(readKey)} />
      <details>
        <summary>钥匙丢了或坏了</summary>
        <div className="admin-auth-panel">
          {recovery?.status === "frozen" ? <p className="admin-auth-desc" role="status">本次恢复已冻结：{FROZEN_REASONS[recovery.frozenReason ?? ""]}。重新发起的，短信和人脸都要从头核验。</p> : null}
          {recovery?.status === "verifying" ? (
            <>
              <p className="admin-auth-desc">短信验证码已发到预留手机号</p>
              <label><span>短信验证码</span><input inputMode="numeric" autoComplete="one-time-code" value={smsCode} onChange={(event) => setSmsCode(event.target.value)} /></label>
              <FaceConsentPhoto key={recovery.id} onChange={setPhoto} />
              <button type="button" disabled={busy || !smsCode.trim() || !photo}
                onClick={() => void run(() => recover(`/${recovery.id}/verify`, { smsCode: smsCode.trim(), facePhoto: photo, faceConsentAccepted: true }))}>提交核验</button>
            </>
          ) : null}
          {recovery?.status === "authorized" ? (
            <>
              <p className="admin-auth-desc">短信和人脸都已核对通过。把新 U 盘插到服务器上，再点「验证并启用」；它的 complex-keys 文件夹会被改写，启用后旧钥匙立即作废。</p>
              <button type="button" disabled={busy} onClick={() => void run(async () => {
                try {
                  await recover(`/${recovery.id}/activate`, { verifyCode: recovery.verifyCode });
                } catch (failure) {
                  throw changeFailure(failure);
                }
              })}>验证并启用</button>
            </>
          ) : null}
          {recovery?.status === "activated" ? <p className="admin-auth-desc" role="status">新钥匙已启用，旧钥匙已失效，请用新 U 盘插盘登录</p> : (
            <>
              <label><span>旧钥匙的情形</span>
                <select value={condition} onChange={(event) => setCondition(event.target.value)}>
                  <option value="lost">丢了</option>
                  <option value="damaged">坏了，插上不能用</option>
                </select>
              </label>
              <button type="button" disabled={busy} onClick={() => void start()}>{recovery ? "重新发起恢复" : "发起恢复"}</button>
            </>
          )}
        </div>
      </details>
    </section>
  );
}
