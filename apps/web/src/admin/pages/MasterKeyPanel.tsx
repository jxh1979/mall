// 文件版本：V0.01
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { FaceConsentPhoto } from "../components/FaceConsentPhoto";
import { changeFailure, FROZEN_REASONS } from "../components/MasterKeyAccessPanel";
import { MasterKeySource } from "../components/MasterKeySource";
import { cnDate } from "../components/RowDetailDrawer";
import { useAdminResource } from "../hooks/useAdminResource";
import { makeDrive, readDrive } from "../security/masterKeyDrive";
import type { AdminPageProps } from "../types";

const BASE = "/api/v1/access/master-key";

const CHANGE_LABELS = { replace: "更换钥匙", handover: "移交给新保管人", holder_update: "登记或更新预留信息" };
const ACTION_LABELS = { replace: "更换", handover: "移交", holder_update: "登记" };
const STATUS_LABELS = { verifying: "等待核验", authorized: "核验通过，待启用", activated: "已办完", frozen: "已冻结" };
type ChangeType = keyof typeof CHANGE_LABELS;

type ChangeRow = {
  id: string; changeType: ChangeType | "recovery"; status: keyof typeof STATUS_LABELS; oldFingerprint: string; newFingerprint: string | null;
  oldKeyCondition: "lost" | "damaged" | null; frozenReason: string | null; createdAt: string; authorizedAt: string | null; activatedAt: string | null;
};
type Reminder = { days: number | null; minDays: number | null; maxDays: number | null };
type MasterKeyView = {
  activeKey: { fingerprint: string; activatedAt: string };
  holder: { registered: boolean; registeredAt: string | null };
  reminder: Reminder;
  changes: ChangeRow[];
};
type Notice = { ok: boolean; text: string };
type Proof = { signature?: string; newKey?: { publicKey: string; keystoreDigest: string; signature: string } };

/**
 * 第十八批 ES 段第 750 条 750-R6、第 752 条 752-R2（PGM:868「持有效旧钥匙插盘授权即可办理更换或移交」「当面验证新钥匙……全部可用后启用新钥匙、
 * 原钥匙同时失效」）：访问治理工作台里只给最高权限本人的「最高权限钥匙」标签，换钥匙、移交、登记预留信息、看办理记录、设更新提醒。
 */
export function MasterKeyPanel({ api }: Pick<AdminPageProps, "api">) {
  const [view, setView] = React.useState<MasterKeyView | null>(null);
  const [type, setType] = React.useState<ChangeType>("replace");
  const [phone, setPhone] = React.useState("");
  const [photo, setPhoto] = React.useState<string | null>(null);
  // 只记选的是哪两个文件夹，点「更换」那一刻才读盘，盘拔了就办不了。
  const [oldDrive, setOldDrive] = React.useState<FileSystemDirectoryHandle | null>(null);
  const [newDrive, setNewDrive] = React.useState<FileSystemDirectoryHandle | null>(null);
  // 这张新盘已经做好钥匙：没收到结果再点时不能重新做，那把可能已经启用，重做就把它改没了。
  const made = React.useRef(false);
  const [busy, setBusy] = React.useState(false);
  const [notice, setNotice] = React.useState<Notice | null>(null);
  const [replaced, setReplaced] = React.useState(false);

  const { loading, error, reload } = useAdminResource(async () => setView(await api.get<MasterKeyView>(BASE)),
    { onError: () => undefined, fallbackMessage: "最高权限钥匙读取失败" });

  async function run(action: () => Promise<void>) {
    setBusy(true);
    setNotice(null);
    try {
      await action();
    } catch (failure) {
      setNotice({ ok: false, text: failure instanceof Error ? failure.message : "办理失败" });
    } finally {
      setBusy(false);
    }
  }

  async function change(prove: (challenge: string) => Promise<Proof>) {
    const { challenge } = await api.post<{ challenge: string }>(`${BASE}/changes/challenge`, { changeType: type });
    const proof = await prove(challenge);
    await api.post(`${BASE}/changes`, {
      changeType: type, challenge, ...proof, ...(type === "replace" ? {} : { holderPhone: phone, holderFacePhoto: photo, faceConsentAccepted: true }),
    }).catch((failure: unknown) => { throw changeFailure(failure, type === "holder_update" ? "没有收到结果，请再登记一次" : undefined); });
    if (type !== "holder_update") {
      // 当前会话已随旧钥匙失效，不再发请求。
      setReplaced(true);
      return;
    }
    setPhone("");
    setPhoto(null);
    setNotice({ ok: true, text: "预留信息已登记" });
    await reload();
  }

  const changeWithBothDrivesHere = (from: FileSystemDirectoryHandle, to: FileSystemDirectoryHandle) => run(() => change(async (challenge) => {
    const old = await readDrive(from);
    if (!made.current) {
      await makeDrive(old, to, view!.activeKey.fingerprint);
      made.current = true;
    }
    const fresh = await readDrive(to);
    return {
      signature: await old.sign(challenge),
      newKey: { publicKey: fresh.publicKey, keystoreDigest: fresh.keystoreDigest, signature: await fresh.sign(challenge) },
    };
  }));

  /** 点了取消不算错，沿用原来选的。 */
  const pickDrive = async (mode: "read" | "readwrite", choose: (drive: FileSystemDirectoryHandle) => void) => {
    const drive = await window.showDirectoryPicker?.({ mode }).catch(() => null);
    if (drive) choose(drive);
  };

  if (replaced) {
    return (
      <div>
        <p role="status">新钥匙已启用，旧钥匙已失效，请用新 U 盘重新登录</p>
        <button type="button" onClick={() => api.onSessionExpired?.()}>去登录</button>
      </div>
    );
  }

  const newKey = type !== "holder_update";
  const blocked = busy || (type !== "replace" && !(photo && /^1\d{10}$/.test(phone.replace(/[\s-]/g, ""))));

  return (
    <AdminDataState loading={loading} error={error} onRetry={() => void reload()}>
      {view ? (
        <div>
          <p>当前钥匙指纹：{view.activeKey.fingerprint}，{cnDate(view.activeKey.activatedAt)} 启用</p>
          <p>预留手机号和人脸：{view.holder.registered ? `已登记（${cnDate(view.holder.registeredAt)}）` : "未登记。没有登记过，以后钥匙丢了或坏了就无法恢复"}</p>

          <h3>办理</h3>
          {notice ? <div className={notice.ok ? "admin-preview" : "admin-inline-error"} role={notice.ok ? "status" : "alert"}>{notice.text}</div> : null}
          <div className="admin-form-grid">
            <label><span>办理类型</span>
              <select value={type} disabled={busy} onChange={(event) => { setType(event.target.value as ChangeType); setNotice(null); }}>
                {Object.entries(CHANGE_LABELS).map(([code, label]) => <option key={code} value={code}>{label}</option>)}
              </select>
            </label>
            {type === "replace" ? null : (
              <>
                <label><span>预留手机号</span><input inputMode="tel" value={phone} onChange={(event) => setPhone(event.target.value)} /></label>
                <FaceConsentPhoto onChange={setPhoto} />
              </>
            )}
          </div>
          {newKey ? <p>启用后旧 U 盘立即作废，新 U 盘的 complex-keys 文件夹会被改写。两张 U 盘都插在服务器上的，直接点「{ACTION_LABELS[type]}」。</p> : null}
          <div className="admin-form-grid">
            <MasterKeySource label={ACTION_LABELS[type]} disabled={blocked}
              {...(newKey ? { fileLabel: "旧 U 盘插在这台电脑上、新 U 盘插在服务器上：选择旧 U 盘里的 master_authority.key，选完就换" } : {})}
              onReady={(readKey) => void run(async () => {
                const sign = await readKey();
                await change(async (challenge) => ({ signature: await sign?.(challenge) }));
              })} />
          </div>
          {!newKey ? null : typeof window.showDirectoryPicker !== "function" ? <p>两张盘都插电脑请用 Edge 或 Chrome，或把新 U 盘插到服务器上</p> : (
            <>
              <p>两张 U 盘都插在这台电脑上：分别选两张 U 盘的根目录，浏览器问能不能往盘里写时点允许。</p>
              <div className="admin-toolbar">
                <button type="button" disabled={busy} onClick={() => void pickDrive("read", setOldDrive)}>选旧 U 盘</button>
                {oldDrive ? <span>已选：{oldDrive.name}</span> : null}
                <button type="button" disabled={busy} onClick={() => void pickDrive("readwrite", (drive) => { made.current = false; setNewDrive(drive); })}>选新 U 盘</button>
                {newDrive ? <span>已选：{newDrive.name}</span> : null}
                <button type="button" data-testid="master-key-both-here" disabled={blocked || !oldDrive || !newDrive}
                  onClick={() => void changeWithBothDrivesHere(oldDrive!, newDrive!)}>{ACTION_LABELS[type]}</button>
              </div>
            </>
          )}

          <ReminderForm initial={view.reminder} busy={busy} onSave={(reminder) => void run(async () => {
            await api.put(`${BASE}/reminder`, reminder);
            setNotice({ ok: true, text: "提醒设置已保存" });
            await reload();
          })} />

          <h3>办理记录</h3>
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="master-key-changes">
              <thead><tr><th>类型</th><th>状态</th><th>旧钥匙指纹</th><th>新钥匙指纹</th><th>冻结原因</th><th>发起时间</th><th>核验通过时间</th><th>启用时间</th></tr></thead>
              <tbody>{view.changes.map((row) => (
                <tr key={row.id}>
                  <td>{row.changeType === "recovery" ? `旧钥匙${row.oldKeyCondition === "damaged" ? "坏" : "丢"}了，恢复` : CHANGE_LABELS[row.changeType]}</td>
                  <td>{STATUS_LABELS[row.status]}</td><td>{row.oldFingerprint}</td><td>{row.newFingerprint ?? "—"}</td>
                  <td>{row.frozenReason ? FROZEN_REASONS[row.frozenReason] : "—"}</td>
                  <td>{cnDate(row.createdAt)}</td><td>{cnDate(row.authorizedAt)}</td><td>{cnDate(row.activatedAt)}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        </div>
      ) : null}
    </AdminDataState>
  );
}

const REMINDER_LABELS = { days: "提醒天数", minDays: "天数下限", maxDays: "天数上限" };

/** PGM:868「业务参数，由最高权限本人设置，不设出厂默认，启用提醒前必须填写，须同时配置上下限」。 */
function ReminderForm({ initial, busy, onSave }: { initial: Reminder; busy: boolean; onSave: (reminder: Reminder) => void }) {
  const [values, setValues] = React.useState<Reminder>({ days: initial.days, minDays: initial.minDays, maxDays: initial.maxDays });
  return (
    <>
      <h3>更新提醒</h3>
      <p>从当前钥匙启用那天算起（点过「知道了」的从那天重新算），满这么多天进后台时弹窗提醒；三项都清空就不提醒。</p>
      {initial.days === null ? <p>未设置，不提醒</p> : null}
      <div className="admin-form-grid">
        {(Object.keys(REMINDER_LABELS) as (keyof Reminder)[]).map((key) => (
          <label key={key}><span>{REMINDER_LABELS[key]}</span>
            <input type="number" min="1" step="1" value={values[key] ?? ""} onChange={(event) => setValues({ ...values, [key]: event.target.value === "" ? null : Number(event.target.value) })} />
          </label>
        ))}
        <button type="button" disabled={busy} onClick={() => onSave(values)}>保存提醒设置</button>
      </div>
    </>
  );
}
