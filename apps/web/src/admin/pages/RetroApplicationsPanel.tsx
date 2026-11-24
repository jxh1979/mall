// 文件版本：V0.01
import React from "react";
import { PermissionButton } from "../security/Can";
import { cnDate } from "../components/RowDetailDrawer";
import type { AdminPageProps } from "../types";

// 第十八批 CR 段第 395 条 395-R1（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后才可执行，
// 追溯的范围与影响金额逐笔留痕。」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 82）：
// 选一个已生效的配置版本（待生效版本的追溯范围还没过完，不收）、填追溯起始日期与理由提交，系统逐笔列出影响金额；最高权限批准后自动多退少补入账。
const MANAGE = ["settlement.config.manage"];
const BASE = "/api/v1/settlement/config/retro-applications";
const CONFIG_TYPE_LABELS: Record<string, string> = { commission_rate: "卡座提成费率" };
const DOCUMENT_TYPE_LABELS: Record<string, string> = { bar_commission_calculation: "卡座提成计提" };
const STATUS_LABELS: Record<string, string> = {
  pending_review: "待最高权限审批", approved: "已批准", rejected: "已驳回", executed: "已执行（已多退少补入账）",
};

type Version = { configType: string; configId: string; summary: string; effectiveFrom: string };
type Item = {
  documentType: string; documentId: string; businessDate: string; originalAmountCent: number; retroAmountCent: number;
  impactCent: number; adjustmentRef?: string | null;
};
type Application = {
  id: string; configType: string; configId: string; retroFrom: string; retroTo: string; reason: string; status: string;
  impactTotalCent: number; items: Item[];
};
type Overview = { versions?: Version[]; applications?: Application[] };

const yuan = (cent: number) => `¥${(Math.abs(cent) / 100).toFixed(2)}`;
const impact = (cent: number) => (cent > 0 ? `少补 ${yuan(cent)}` : cent < 0 ? `多退 ${yuan(cent)}` : yuan(0));

export function RetroApplicationsPanel({ api, effectivePermissions, isMaster }:
  Pick<AdminPageProps, "api" | "effectivePermissions"> & { isMaster: boolean }) {
  const [data, setData] = React.useState<Overview>({});
  const [version, setVersion] = React.useState("");
  const [retroFrom, setRetroFrom] = React.useState("");
  const [reason, setReason] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");

  const reload = React.useCallback(async () => {
    setData((await api.get<Overview>(BASE)) ?? {});
  }, [api]);
  React.useEffect(() => { void reload().catch((e) => setError(e instanceof Error ? e.message : "追溯适用申请读取失败")); }, [reload]);

  async function submit() {
    const [configType, configId] = version.split("|");
    if (!configId) { setError("请选择配置版本。"); return; }
    if (!retroFrom) { setError("追溯起始日期必填。"); return; }
    if (!reason.trim()) { setError("理由必填。"); return; }
    setBusy(true);
    setError("");
    try {
      await api.post(BASE, { configType, configId, retroFrom, reason: reason.trim() });
      setReason("");
      await reload();
    } catch (e) {
      setError(e instanceof Error ? e.message : "提交失败");
    } finally {
      setBusy(false);
    }
  }

  return (
    <div data-testid="retro-applications-panel">
      <p className="admin-muted-action">
        新版本原则上只对生效日之后的业务适用；确需追溯到生效日之前的，在此单独申请、写明追溯起始日期与理由（追溯到该版本生效起始日期前一日）。
        系统按新版本逐笔重算、列出每笔影响金额，经最高权限审批后自动多退少补入账（最高权限本人提交的直接执行），原单据锁定的版本不改。
      </p>
      <div className="admin-form-row" data-testid="retro-form">
        <label>配置版本<select data-testid="retro-version" value={version} onChange={(e) => setVersion(e.target.value)}>
          <option value="">请选择已生效的版本</option>
          {(data.versions ?? []).map((v) => (
            <option key={`${v.configType}|${v.configId}`} value={`${v.configType}|${v.configId}`}>
              {v.summary}（生效起始日期 {cnDate(v.effectiveFrom)}）
            </option>
          ))}
        </select></label>
        <label>追溯起始日期<input data-testid="retro-from" type="date" value={retroFrom} onChange={(e) => setRetroFrom(e.target.value)} /></label>
        <label>理由<input data-testid="retro-reason" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="retro-submit" disabled={busy}
          onClick={() => void submit()}>{isMaster ? "提交（最高权限本人提交即执行）" : "提交最高权限审批"}</PermissionButton>
      </div>
      {error ? <p className="admin-error" data-testid="retro-error">{error}</p> : null}
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="retro-applications">
          <thead><tr><th>配置版本</th><th>追溯范围</th><th>理由</th><th>状态</th><th>影响金额合计</th><th>逐笔明细</th></tr></thead>
          <tbody>{(data.applications ?? []).map((a) => (
            <tr key={a.id} data-testid={`retro-application-${a.id}`}>
              <td>{CONFIG_TYPE_LABELS[a.configType] ?? "其他配置"} {a.configId}</td>
              <td>{cnDate(a.retroFrom)} 至 {cnDate(a.retroTo)}</td>
              <td>{a.reason}</td>
              <td>{STATUS_LABELS[a.status] ?? "其他状态"}</td>
              <td>{impact(a.impactTotalCent)}</td>
              <td>{a.items.length === 0 ? "无影响金额" : (
                <ul>{a.items.map((i) => (
                  <li key={`${i.documentType}|${i.documentId}`} data-testid={`retro-item-${a.id}-${i.documentId}`}>
                    {DOCUMENT_TYPE_LABELS[i.documentType] ?? "其他单据"} {i.documentId}（营业日 {cnDate(i.businessDate)}）：原 {yuan(i.originalAmountCent)}，
                    重算 {yuan(i.retroAmountCent)}，{impact(i.impactCent)}{i.adjustmentRef ? `，调整记录 ${i.adjustmentRef}` : ""}
                  </li>
                ))}</ul>
              )}</td>
            </tr>
          ))}</tbody>
        </table>
      </div>
    </div>
  );
}
