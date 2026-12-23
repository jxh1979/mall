// 文件版本：V0.01
import React from "react";
import { withBase } from "../../basePath";
import { ApiError } from "../../shared/apiError";
import { adminRoutes } from "../adminRoutes";
import { AdminDataState } from "../components/AdminDataState";
import { FormModal } from "../components/FormModal";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { cnDate } from "../components/RowDetailDrawer";
import { useAdminResource } from "../hooks/useAdminResource";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps, GovernanceProjectRow } from "../types";

// 第 1058 条 1058-R3（BSM「上线前必须指定的工作」：「有一项没填完，就不能确认上线。本综合体用不到的项目，写明原因后标为不适用。」
// 「系统查得到的，由系统核对是否已配好；系统查不到的，由负责人填写结果并附凭证。全部完成后由最高权限本人确认上线」；规矩 110）。
const MANAGE = ["ops.production_readiness.manage"];
const STATUS_LABELS = { done: "已完成", missing: "还差", not_applicable: "不适用" };

type GoLiveItem = {
  key: string; category: string; name: string; mode: "auto" | "manual"; fillWhere: string; pageIds: string[]; fillOwner: string;
  status: keyof typeof STATUS_LABELS; missing: string[]; result: string | null; evidenceAttachmentIds: string[]; notApplicableReason: string | null;
  filledByName: string | null; filledAt: string | null;
};
type GoLiveOverview = { remainingCount: number; items: GoLiveItem[]; confirmation: { confirmedByName: string; confirmedAt: string } | null };

export function GoLivePanel(props: AdminPageProps) {
  const { api, user, setGlobalError } = props;
  const [projects, setProjects] = React.useState<GovernanceProjectRow[] | null>(null);
  const [projectId, setProjectId] = React.useState("");
  const { loading, error, reload } = useAdminResource(async () => {
    const rows = await api.get<GovernanceProjectRow[]>("/api/v1/platform/projects").catch((e: unknown) => {
      // 没有权限读综合体清单的账号，只办本人所在的综合体。
      if (e instanceof ApiError && e.detail.status === 403 && user.organizationId) return [{ id: user.organizationId, name: "本人所在综合体" }];
      throw e;
    });
    setProjects(rows);
    setProjectId(rows[0]?.id ?? "");
  }, { onStart: () => setGlobalError(null), onError: setGlobalError, fallbackMessage: "综合体清单读取失败" });

  if (!projects) return <AdminDataState loading={loading} error={error} onRetry={reload}>{null}</AdminDataState>;
  if (!projectId) return <div className="admin-state">还没有综合体，请先在「集团/综合体拓扑」新建。</div>;
  return (
    <>
      <div className="admin-form-row">
        <label>综合体<select data-testid="go-live-project" value={projectId} onChange={(event) => setProjectId(event.target.value)}>
          {projects.map((project) => <option key={project.id} value={project.id}>{project.name ?? "未命名综合体"}</option>)}
        </select></label>
      </div>
      <GoLiveList key={projectId} {...props} projectId={projectId} />
    </>
  );
}

function GoLiveList({ api, user, setGlobalError, effectivePermissions, projectId }: AdminPageProps & { projectId: string }) {
  const [view, setView] = React.useState<GoLiveOverview | null>(null);
  const [form, setForm] = React.useState<{ item: GoLiveItem; action: "fill" | "not_applicable" } | null>(null);
  const [text, setText] = React.useState("");
  const [proofs, setProofs] = React.useState<{ id: string; name: string }[]>([]);
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const { loading, error: loadError, reload } = useAdminResource(
    async () => setView(await api.getData!<GoLiveOverview>(`/api/v1/ops/go-live?project_id=${encodeURIComponent(projectId)}`)),
    { onStart: () => setGlobalError(null), onError: setGlobalError, fallbackMessage: "上线流程读取失败" });
  const filling = form?.action === "fill";

  function open(item: GoLiveItem, action: "fill" | "not_applicable") {
    setForm({ item, action });
    setText(action === "fill" ? item.result ?? "" : "");
    setProofs(item.evidenceAttachmentIds.map((id, index) => ({ id, name: `已有凭证 ${index + 1}` })));
    setError("");
  }

  async function run(work: () => Promise<unknown>) {
    setBusy(true);
    setError("");
    setGlobalError(null);
    try {
      await work();
      setForm(null);
      await reload();
    } catch (e) {
      const message = e instanceof Error ? e.message : "操作失败，请稍后重试。";
      if (form) setError(message);
      else setGlobalError(message);
    } finally {
      setBusy(false);
    }
  }

  const change = (item: GoLiveItem, body: Record<string, unknown>) =>
    run(() => api.put(`/api/v1/ops/go-live/items/${encodeURIComponent(item.key)}`, { projectId, ...body }));

  async function upload(files: FileList | null) {
    if (!files?.length || !api.postForm) return;
    setBusy(true);
    setError("");
    try {
      for (const file of Array.from(files)) {
        const data = new FormData();
        data.append("file", file);
        data.append("business_type", "go_live_entry");
        data.append("business_id", projectId);
        const saved = await api.postForm<{ id: string }>("/api/v1/evidence/attachments/upload", data);
        setProofs((current) => [...current, { id: saved.id, name: file.name }]);
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : "凭证上传失败");
    } finally {
      setBusy(false);
    }
  }

  function row(item: GoLiveItem) {
    return (
      <tr key={item.key} data-testid={`go-live-item-${item.key}`}>
        <td>{item.name}</td>
        <td>
          <strong>{STATUS_LABELS[item.status]}</strong>
          {item.missing.length ? <ul>{item.missing.map((line) => <li key={line}>{line}</li>)}</ul> : null}
          {item.notApplicableReason ? <div>原因：{item.notApplicableReason}</div> : null}
          {item.result ? <div>{item.result}{item.evidenceAttachmentIds.map((id, index) => (
            <a key={id} href={withBase(`/api/v1/evidence/attachments/${encodeURIComponent(id)}/file`)} target="_blank" rel="noreferrer"> 凭证{index + 1}</a>
          ))}</div> : null}
          {item.filledAt ? <div className="admin-muted-action">{item.filledByName} · {cnDate(item.filledAt)}</div> : null}
        </td>
        <td>
          {item.fillWhere}<div className="admin-muted-action">{item.fillOwner}</div>
          {adminRoutes.filter((route) => item.pageIds.includes(route.pageId)).map((route) => (
            // 整页打开：没有那一页权限的人会看到「权限不足」，站内跳转遇到没权限不出声。
            <div key={route.pageId}><a href={withBase(route.route)}>去填写：{route.label}</a></div>
          ))}
        </td>
        <td className="admin-op-col">
          {item.mode === "manual" && item.status !== "not_applicable" ? <PermissionButton className="admin-secondary-button" permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy}
            data-testid={`go-live-fill-${item.key}`} onClick={() => open(item, "fill")}>{item.result ? "重新填写" : "填写结果"}</PermissionButton> : null}
          {item.status === "not_applicable"
            ? <PermissionButton className="admin-secondary-button" permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy} data-testid={`go-live-withdraw-${item.key}`}
              onClick={() => void change(item, { action: "withdraw" })}>撤回不适用</PermissionButton>
            : <PermissionButton className="admin-secondary-button" permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy} data-testid={`go-live-not-applicable-${item.key}`}
              onClick={() => open(item, "not_applicable")}>标为不适用</PermissionButton>}
        </td>
      </tr>
    );
  }

  const isMaster = user.id === "usr_master_authority";
  const remaining = view?.remainingCount ?? 0;
  const confirmHint = remaining ? `还差 ${remaining} 项，填完才能确认上线` : isMaster ? "" : "都已齐全，由最高权限本人确认上线";
  return (
    <AdminDataState loading={loading && !view} error={loadError} onRetry={reload}>
      {view ? (
        <>
          <div className="admin-state" data-testid="go-live-summary">{remaining ? `还差 ${remaining} 项` : "没有还差的项"}</div>
          {[...new Set(view.items.map((item) => item.category))].map((category) => {
            const items = view.items.filter((item) => item.category === category);
            const missing = items.filter((item) => item.status === "missing").length;
            return (
              <section key={category}>
                <h3 data-testid="go-live-category">{category}{missing ? `（还差 ${missing} 项）` : ""}</h3>
                <div className="admin-table-scroll">
                  <table className="admin-table">
                    <thead><tr><th>项目</th><th>状态</th><th>在哪里填、由谁填</th><th>操作</th></tr></thead>
                    <tbody>{items.map(row)}</tbody>
                  </table>
                </div>
              </section>
            );
          })}
          {view.confirmation
            ? <div className="admin-state" data-testid="go-live-confirmed">{view.confirmation.confirmedByName}已于{cnDate(view.confirmation.confirmedAt)}确认本综合体上线</div>
            : <div className="admin-form-row">
              <HighRiskConfirm label="确认上线" impact="记下本综合体由谁在什么时间确认上线，确认后不能撤销。" disabled={busy || remaining > 0 || !isMaster}
                disabledHint={confirmHint} onConfirm={() => void run(() => api.post("/api/v1/ops/go-live/confirm", { projectId }))}
                permissionsState={effectivePermissions} permissions={MANAGE} data-testid="go-live-confirm" />
              <span className="admin-muted-action" data-testid="go-live-confirm-hint">{confirmHint}</span>
            </div>}
          <FormModal open={form !== null} testId="go-live-form" submitTestId="go-live-form-submit" submitLabel="保存" submitting={busy} error={error}
            title={form ? `${filling ? "填写结果" : "标为不适用"} · ${form.item.name}` : ""} description={filling ? form?.item.missing.join("；") : undefined}
            validate={() => !text.trim() ? (filling ? "请填写结果。" : "请写明不适用的原因。") : filling && !proofs.length ? "请上传凭证。" : null}
            onSubmit={() => form && void change(form.item, filling
              ? { action: "fill", result: text.trim(), evidenceAttachmentIds: proofs.map((proof) => proof.id) }
              : { action: "not_applicable", notApplicableReason: text.trim() })}
            onClose={() => setForm(null)}>
            <label>{filling ? "结果" : "不适用的原因"}<textarea data-testid="go-live-text" rows={4} value={text} onChange={(event) => setText(event.target.value)} /></label>
            {filling ? (
              <>
                <label>凭证（照片或视频，可多选）<input data-testid="go-live-evidence" type="file" multiple accept="image/*,video/*" disabled={busy}
                  onChange={(event) => { void upload(event.target.files); event.target.value = ""; }} /></label>
                <ul>{proofs.map((proof) => <li key={proof.id}>{proof.name} <button type="button" className="admin-secondary-button" disabled={busy}
                  onClick={() => setProofs((current) => current.filter((one) => one.id !== proof.id))}>移除</button></li>)}</ul>
              </>
            ) : null}
          </FormModal>
        </>
      ) : null}
    </AdminDataState>
  );
}
