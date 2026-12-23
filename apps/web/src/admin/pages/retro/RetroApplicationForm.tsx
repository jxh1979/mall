// 文件版本：V0.02
import React from "react";
import type { AdminPageProps, GovernanceProjectRow } from "../../types";
import { ApiError } from "../../../shared/apiError";
import { PermissionButton } from "../../security/Can";
import { cnDate } from "../../components/RowDetailDrawer";
import { RETRO_CONFIG_TYPE_LABELS, RETRO_REASON_LABELS } from "../../i18n/retroLabels";
import { RETRO_BASE, writeRetro, type RetroApplication } from "./RetroApplicationSummary";

// 第十八批 DH 段第 395 条 E1-R17（BSM:521「必须单独申请、说明追溯范围与理由，经最高权限审批后才可执行」；追-7 退回改后再交；追-10 原因分类；
// 追-32、追-34 截止日最晚生效当天、当天只收启用时刻之前的单；追-35 全平台默认版本勾选综合体；已-12 最高权限「先算给我看」；已-14③ 必须上传合同或凭证）：
// 提交与改后再交共用一张表。提交被 409 RETRO_NOT_ALLOWED 拦、句子里有「追溯激励」时给「去申请追溯激励」，带上同一份五项（E1-RF6 二）。
export type RetroVersion = {
  configType: string; configId: string; summary: string; effectiveFrom: string; activatedAt?: string | null;
  projectId?: string | null; replaced: boolean;
};
export type RetroIncentivePrefill = { configType: string; configId: string; retroFrom: string; retroTo: string | null; projectIds: string[] | null; label: string };

const MANAGE = ["settlement.config.manage"];

function dayBefore(date: string): string {
  const d = new Date(`${date}T00:00:00Z`);
  d.setUTCDate(d.getUTCDate() - 1);
  return d.toISOString().slice(0, 10);
}

type Props = Pick<AdminPageProps, "api" | "effectivePermissions"> & {
  versions: RetroVersion[]; isMaster: boolean; resubmit?: RetroApplication;
  onDone: (app: RetroApplication) => void; onIncentive: (prefill: RetroIncentivePrefill) => void;
};

export function RetroApplicationForm({ api, effectivePermissions, versions, isMaster, resubmit, onDone, onIncentive }: Props) {
  const [configType, setConfigType] = React.useState(resubmit?.configType ?? "");
  const [configId, setConfigId] = React.useState(resubmit?.configId ?? "");
  const [retroFrom, setRetroFrom] = React.useState(resubmit?.retroFrom ?? "");
  const [retroTo, setRetroTo] = React.useState(resubmit?.retroTo ?? "");
  const [projects, setProjects] = React.useState<GovernanceProjectRow[]>([]);
  // null＝全选（不传 project_ids＝全部启用中的综合体）。
  const [picked, setPicked] = React.useState<string[] | null>(resubmit?.allProjects ? resubmit.projectIds : null);
  const [reasonCategory, setReasonCategory] = React.useState(resubmit?.reasonCategory ?? "");
  const [reason, setReason] = React.useState(resubmit?.reason ?? "");
  const [evidence, setEvidence] = React.useState<{ id: string; name: string }[]>(
    (resubmit?.evidenceAttachmentIds ?? []).map((id, i) => ({ id, name: `已上传凭证 ${i + 1}` })));
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const [incentive, setIncentive] = React.useState<RetroIncentivePrefill | null>(null);

  const version = versions.find((v) => v.configType === configType && v.configId === configId);
  const platformDefault = version != null && !version.projectId;

  React.useEffect(() => {
    if (!platformDefault || projects.length) return;
    api.get<GovernanceProjectRow[]>("/api/v1/platform/projects").then((rows) => setProjects(Array.isArray(rows) ? rows : [])).catch(() => setProjects([]));
  }, [api, platformDefault, projects.length]);

  function pickVersion(id: string) {
    setConfigId(id);
    const v = versions.find((x) => x.configType === configType && x.configId === id);
    setRetroTo(v ? dayBefore(v.effectiveFrom) : "");
    setPicked(null);
  }

  async function upload(files: FileList | null) {
    setError("");
    try {
      for (const file of Array.from(files ?? [])) {
        if (!api.postForm) throw new Error("当前环境不能上传附件");
        const form = new FormData();
        form.append("file", file);
        form.append("business_type", "settlement_config_retro_application");
        const saved = await api.postForm<{ id: string }>("/api/v1/evidence/attachments/upload", form);
        setEvidence((cur) => [...cur, { id: saved.id, name: file.name }]);
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : "凭证上传失败");
    }
  }

  async function submit() {
    setIncentive(null);
    const invalid = !version ? "请选择配置版本。" : !retroFrom ? "追溯起始日期必填。"
      : retroTo && retroFrom > retroTo ? "追溯起始日期不能晚于截止日期。"
      : retroTo && retroTo > version.effectiveFrom ? "追溯截止日期最晚为该版本生效起始日期当天。"
      : !reasonCategory ? "请选择原因分类。" : !reason.trim() ? "理由必填。"
      : evidence.length === 0 ? "请上传合同或凭证（至少一份）。" : "";
    if (invalid) { setError(invalid); return; }
    const projectIds = platformDefault && picked ? picked : null;
    setBusy(true);
    setError("");
    try {
      const app = await writeRetro(api, resubmit ? `${RETRO_BASE}/${encodeURIComponent(resubmit.id)}/resubmit` : RETRO_BASE, {
        configType, configId, retroFrom, retroTo: retroTo || null, projectIds, reasonCategory, reason: reason.trim(),
        evidenceAttachmentIds: evidence.map((e) => e.id),
      });
      onDone(app);
    } catch (e) {
      const message = e instanceof Error ? e.message : "提交失败";
      setError(message);
      if (e instanceof ApiError && e.detailCode === "RETRO_NOT_ALLOWED" && message.includes("追溯激励")) {
        setIncentive({ configType, configId, retroFrom, retroTo: retroTo || null, projectIds, label: version?.summary ?? "" });
      }
    } finally {
      setBusy(false);
    }
  }

  const choices = versions.filter((v) => v.configType === configType);
  return (
    <div className="admin-form-row" data-testid={resubmit ? "retro-resubmit-form" : "retro-form"}>
      <label>费种<select data-testid="retro-config-type" value={configType} disabled={!!resubmit}
        onChange={(e) => { setConfigType(e.target.value); setConfigId(""); setRetroTo(""); }}>
        <option value="">请选择费种</option>
        {Object.entries(RETRO_CONFIG_TYPE_LABELS).map(([code, label]) => <option key={code} value={code}>{label}</option>)}
      </select></label>
      {configType === "commission_rate" ? <span className="admin-muted-action">提成率正常调整只往后生效；只有录错了才能在这里更正。</span> : null}
      <label>配置版本<select data-testid="retro-version" value={configId} disabled={!!resubmit} onChange={(e) => pickVersion(e.target.value)}>
        <option value="">请选择版本</option>
        {choices.map((v) => (
          <option key={v.configId} value={v.configId}>{v.summary}（生效起始日期 {cnDate(v.effectiveFrom)}）{v.replaced ? "（曾用）" : ""}</option>
        ))}
      </select></label>
      <label>追溯起始日期<input data-testid="retro-from" type="date" value={retroFrom} onChange={(e) => setRetroFrom(e.target.value)} /></label>
      <label>追溯截止日期<input data-testid="retro-to" type="date" value={retroTo} max={version?.effectiveFrom} onChange={(e) => setRetroTo(e.target.value)} /></label>
      {version && retroTo === version.effectiveFrom
        ? <span className="admin-muted-action">截止日为生效当天：只收启用时刻{version.activatedAt ? ` ${cnDate(version.activatedAt)}` : ""}之前的单。</span> : null}
      {platformDefault && projects.length ? (
        <fieldset data-testid="retro-projects"><legend>涉及综合体（默认全选）</legend>
          {projects.map((p) => (
            <label key={p.id}><input type="checkbox" data-testid={`retro-project-${p.id}`} checked={picked ? picked.includes(p.id) : true}
              onChange={(e) => {
                const all = picked ?? projects.map((x) => x.id);
                const next = e.target.checked ? [...all, p.id] : all.filter((x) => x !== p.id);
                setPicked(next.length === projects.length ? null : next);
              }} />{p.name ?? "未命名综合体"}</label>
          ))}
        </fieldset>
      ) : null}
      <label>原因分类<select data-testid="retro-reason-category" value={reasonCategory} onChange={(e) => setReasonCategory(e.target.value)}>
        <option value="">请选择原因</option>
        {Object.entries(RETRO_REASON_LABELS).map(([code, label]) => <option key={code} value={code}>{label}</option>)}
      </select></label>
      <label>理由<input data-testid="retro-reason" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <label>合同或凭证<input data-testid="retro-evidence" type="file" multiple onChange={(e) => { void upload(e.target.files); e.target.value = ""; }} /></label>
      <ul data-testid="retro-evidence-list">{evidence.map((f) => (
        <li key={f.id}>{f.name}<button type="button" onClick={() => setEvidence((cur) => cur.filter((x) => x.id !== f.id))}>移除</button></li>
      ))}</ul>
      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="retro-submit" disabled={busy}
        onClick={() => void submit()}>{resubmit ? "改后再交" : isMaster ? "先算给我看" : "提交最高权限审批"}</PermissionButton>
      {error ? <p className="admin-error" data-testid="retro-error">{error}</p> : null}
      {incentive ? <button type="button" data-testid="retro-go-incentive" onClick={() => onIncentive(incentive)}>去申请追溯激励</button> : null}
    </div>
  );
}
