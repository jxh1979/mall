// 文件版本：V0.02
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { useAdminResource } from "../hooks/useAdminResource";
import { accountText } from "../format/ids";
import type { AccessUserRow, AdminPageProps } from "../types";

const BASE = "/api/v1/access/platform-admins";
const APPOINT_IMPACT = "设好后他会立即退出，要重新登录；可以管全部综合体的日常运维；资金、敏感数据、删除、最终审批要另外逐项授予；"
  + "他不能再当能耗主管、复抄核实人、能耗最终审批人和设施工单的验收确认人，请先换人";

const LIMIT_LABELS = { limitValue: "人数上限", minValue: "上限最小可填", maxValue: "上限最大可填" };
type Limit = Record<keyof typeof LIMIT_LABELS, number | null>;
type View = Limit & { activeCount: number; items: { userId: string; username: string; displayName: string | null; hasStaffProfile: boolean }[] };
type Disabled = { remainingHighRiskPermissions?: { permissionName: string }[] };
type Profile = { userId?: string | null; name?: string | null; merchantId?: string | null; registrationStatus?: string; employmentStatus?: string };

/** 第 1103 条 1103-R4（BSM:588、BSM:576）：访问治理工作台里只给最高权限本人的「平台管理员」标签，填人数上限、看在用名单、停用、把在职员工设为平台管理员。 */
export function PlatformAdminPanel({ api, users }: Pick<AdminPageProps, "api"> & { users: AccessUserRow[] }) {
  const [view, setView] = React.useState<View | null>(null);
  const [profiles, setProfiles] = React.useState<Profile[]>([]);
  const [limit, setLimit] = React.useState<Limit>({ limitValue: null, minValue: null, maxValue: null });
  const [reasons, setReasons] = React.useState({ limit: "", disable: "", appoint: "" });
  const [chosen, setChosen] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [notice, setNotice] = React.useState<{ ok: boolean; text: string } | null>(null);

  const { loading, error, reload } = useAdminResource(async () => {
    const [next, staff] = await Promise.all([api.getData!<View>(BASE), api.get<Profile[]>("/api/v1/staff/profiles")]);
    setView(next);
    setProfiles(staff);
    setLimit({ limitValue: next.limitValue, minValue: next.minValue, maxValue: next.maxValue });
  }, { onError: () => undefined, fallbackMessage: "平台管理员读取失败" });

  async function run(action: () => Promise<string>) {
    setBusy(true);
    setNotice(null);
    try {
      setNotice({ ok: true, text: await action() });
      setReasons({ limit: "", disable: "", appoint: "" });
      setChosen("");
      await reload();
    } catch (failure) {
      setNotice({ ok: false, text: failure instanceof Error ? failure.message : "办理失败" });
    } finally {
      setBusy(false);
    }
  }

  const reasonField = (key: keyof typeof reasons, label: string) => (
    <label><span>{label}</span><input value={reasons[key]} onChange={(event) => setReasons({ ...reasons, [key]: event.target.value })} /></label>
  );
  const usernames = new Map(users.map((row) => [row.id, row.username]));
  const admins = new Set(view?.items.map((row) => row.userId));
  const candidates = profiles.filter((row) => row.userId && !admins.has(row.userId) && !row.merchantId && row.registrationStatus === "approved"
    && ["employed", "trial"].includes(row.employmentStatus ?? ""));

  return (
    <AdminDataState loading={loading} error={error} onRetry={() => void reload()}>
      {view ? (
        <div>
          {notice ? <div className={notice.ok ? "admin-preview" : "admin-inline-error"} role={notice.ok ? "status" : "alert"}>{notice.text}</div> : null}
          <h3>人数上限</h3>
          <p>现有 {view.activeCount} 人，上限{view.limitValue === null ? "还没填" : ` ${view.limitValue} 人`}。改到比现有人数少也行，只是不能再设新的。</p>
          <div className="admin-form-grid">
            {(Object.keys(LIMIT_LABELS) as (keyof Limit)[]).map((key) => (
              <label key={key}><span>{LIMIT_LABELS[key]}</span>
                <input type="number" min="1" step="1" value={limit[key] ?? ""}
                  onChange={(event) => setLimit({ ...limit, [key]: event.target.value === "" ? null : Number(event.target.value) })} />
              </label>
            ))}
            {reasonField("limit", "改上限缘由")}
            <button type="button" disabled={busy} onClick={() => void run(async () => {
              await api.put(`${BASE}/limit`, { ...limit, reason: reasons.limit });
              return "人数上限已保存";
            })}>保存人数上限</button>
          </div>

          <h3>在用的平台管理员</h3>
          <div className="admin-form-grid">{reasonField("disable", "停用缘由")}</div>
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="platform-admin-list">
              <thead><tr><th>平台管理员</th><th>来源</th><th>操作</th></tr></thead>
              <tbody>{view.items.map((row) => (
                <tr key={row.userId}>
                  <td>{accountText({ id: row.userId, username: row.username, staffName: row.displayName })}</td>
                  <td>{row.hasStaffProfile ? "员工" : "部署时建的账号"}</td>
                  <td>
                    <HighRiskConfirm label="停用" irreversible={false} data-testid={`platform-admin-disable-${row.userId}`}
                      impact="停用后立即退出登录；员工改回普通员工，部署时建的账号不能再登录"
                      disabled={busy || !reasons.disable.trim()} disabledHint="先填停用缘由"
                      onConfirm={() => void run(async () => {
                        const done = await api.post<Disabled>(`${BASE}/${encodeURIComponent(row.userId)}/disable`, { reason: reasons.disable });
                        const held = (done.remainingHighRiskPermissions ?? []).map((item) => item.permissionName).join("、");
                        return held ? `已停用。他仍持有：${held}。这些权限还在，要收回请到授权页撤` : "已停用";
                      })} />
                  </td>
                </tr>
              ))}</tbody>
            </table>
          </div>

          <h3>设为平台管理员</h3>
          <p>只列在职或试岗的公司员工；待入职的请先到员工档案改成在职</p>
          <div className="admin-form-grid">
            <label><span>员工</span>
              <select value={chosen} onChange={(event) => setChosen(event.target.value)}>
                <option value="">请选择员工</option>
                {candidates.map((row) => <option key={row.userId} value={row.userId!}>{accountText({ id: row.userId!, username: usernames.get(row.userId!) ?? row.userId!, staffName: row.name })}</option>)}
              </select>
            </label>
            {reasonField("appoint", "设为缘由")}
            <HighRiskConfirm label="设为平台管理员" irreversible={false} data-testid="platform-admin-appoint" impact={APPOINT_IMPACT}
              disabled={busy || view.limitValue === null || !chosen || !reasons.appoint.trim()} disabledHint="先选员工、填缘由"
              onConfirm={() => void run(async () => {
                await api.post(`${BASE}/${encodeURIComponent(chosen)}`, { reason: reasons.appoint });
                return "已设为平台管理员";
              })} />
            {view.limitValue === null ? <span>先填人数上限</span> : null}
          </div>
        </div>
      ) : null}
    </AdminDataState>
  );
}
