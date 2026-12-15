// 文件版本：V0.02
import React from "react";
import type { AdminPageProps } from "../../types";
import { cnDate } from "../../components/RowDetailDrawer";
import { RETRO_REASON_LABELS, RETRO_STATUS_LABELS, retroImpact } from "../../i18n/retroLabels";
import { RETRO_BASE, type RetroApplication } from "./RetroApplicationSummary";
import { RetroApplicationForm, type RetroIncentivePrefill, type RetroVersion } from "./RetroApplicationForm";
import { RetroApplicationDetail } from "./RetroApplicationDetail";
import { RetroIncentivePanel } from "./RetroIncentivePanel";
import { PoolOverflowPanel } from "./PoolOverflowPanel";

// 第十八批 CR 段第 395 条 395-R1、DH 段 E1-R17（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后才可执行，
// 追溯的范围与影响金额逐笔留痕。」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 82）：
// 结算配置中心「追溯适用申请」页签——提交表、申请列表、点开看详情；追溯激励面板挂在这里（不另开页面）。
// 地址带 ?retro_application_id= 时直接打开该份详情（日结页、结算审阅页点过来）。
type Overview = { versions?: RetroVersion[]; applications?: RetroApplication[] };

function focusFromUrl(): string {
  return typeof window === "undefined" ? "" : new URLSearchParams(window.location.search).get("retro_application_id") ?? "";
}

export function RetroApplicationsPanel({ api, effectivePermissions, isMaster, userId }:
  Pick<AdminPageProps, "api" | "effectivePermissions"> & { isMaster: boolean; userId: string }) {
  const [data, setData] = React.useState<Overview>({});
  const [openId, setOpenId] = React.useState(focusFromUrl);
  // 提交响应里的提示（追-20「提交提示」）带进刚打开的详情；GET 详情不带提示。
  const [openHints, setOpenHints] = React.useState<string[] | null>(null);
  const [incentive, setIncentive] = React.useState<RetroIncentivePrefill | null>(null);
  const [formKey, setFormKey] = React.useState(0);
  const [error, setError] = React.useState("");

  const reload = React.useCallback(async () => {
    try { setData((await api.get<Overview>(RETRO_BASE)) ?? {}); } catch (e) { setError(e instanceof Error ? e.message : "追溯适用申请读取失败"); }
  }, [api]);
  React.useEffect(() => { void reload(); }, [reload]);
  const versions = data.versions ?? [];

  return (
    <div data-testid="retro-applications-panel">
      <p className="admin-muted-action">
        新版本原则上只对生效日之后的业务适用；确需追溯到生效日之前的，在此单独申请：选费种与版本、写明追溯起止、原因与理由并上传合同或凭证。
        系统按新版本逐笔重算、列出每笔影响金额，经最高权限审批后自动多退少补（最高权限本人提交的先算给本人看、再点执行），原单据锁定的版本不改。
      </p>
      <RetroApplicationForm key={formKey} api={api} effectivePermissions={effectivePermissions} versions={versions} isMaster={isMaster}
        onIncentive={setIncentive} onDone={(app) => { setFormKey((k) => k + 1); setOpenId(app.id); setOpenHints(app.hints ?? null); void reload(); }} />
      {error ? <p className="admin-error">{error}</p> : null}
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="retro-applications">
          <thead><tr><th>费种</th><th>版本</th><th>追溯范围</th><th>原因</th><th>状态</th><th>影响金额合计</th><th>详情</th></tr></thead>
          <tbody>{(data.applications ?? []).map((a) => (
            <tr key={a.id} data-testid={`retro-application-${a.id}`}>
              <td>{a.feeLabel}</td>
              <td>{a.versionLabel}{a.versionReplaced ? "（该版已被替换）" : ""}</td>
              <td>{cnDate(a.retroFrom)} 至 {cnDate(a.retroTo)}</td>
              <td>{RETRO_REASON_LABELS[a.reasonCategory] ?? "其他"}：{a.reason}</td>
              <td>{RETRO_STATUS_LABELS[a.status] ?? "其他状态"}</td>
              <td>{retroImpact(a.netImpactCent ?? a.executedImpactCent ?? a.submittedImpactCent)}</td>
              <td><button type="button" data-testid={`retro-open-${a.id}`} onClick={() => { setOpenId(a.id); setOpenHints(null); }}>查看</button></td>
            </tr>
          ))}</tbody>
        </table>
      </div>
      {openId ? <RetroApplicationDetail key={openId} api={api} effectivePermissions={effectivePermissions} id={openId} versions={versions}
        isMaster={isMaster} userId={userId} submitHints={openHints} onChanged={() => void reload()} onIncentive={setIncentive} /> : null}
      <RetroIncentivePanel key={incentive ? `${incentive.configId}|${incentive.retroFrom}` : "list"} api={api} effectivePermissions={effectivePermissions}
        userId={userId} isMaster={isMaster} prefill={incentive} />
      <PoolOverflowPanel api={api} effectivePermissions={effectivePermissions} userId={userId} isMaster={isMaster} />
    </div>
  );
}
