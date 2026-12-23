// 文件版本：V0.01
import React from "react";
import type { AdminApiClient, GovernanceProjectRow } from "../types";

// 第 1058 条 1058-R4（BSM「上线前必须指定的工作」：「哪家公司管哪个综合体」）：公司详情里列已关联的综合体；添加只限最高权限本人（后端同判）。
export function BusinessEntityProjects({ api, entityId, projects, canAdd }: {
  api: AdminApiClient; entityId: string; projects: GovernanceProjectRow[]; canAdd: boolean;
}) {
  const path = `/api/v1/platform/business-entities/${encodeURIComponent(entityId)}/projects`;
  const [linked, setLinked] = React.useState<{ id: string; name: string }[] | null>(null);
  const [projectId, setProjectId] = React.useState("");
  const [reason, setReason] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");

  const run = React.useCallback(async (work: () => Promise<unknown>) => {
    setBusy(true);
    setError("");
    try {
      await work();
      setLinked(await api.get(path));
      setProjectId("");
      setReason("");
    } catch (e) {
      setError(e instanceof Error ? e.message : "操作失败，请稍后重试。");
    } finally {
      setBusy(false);
    }
  }, [api, path]);
  React.useEffect(() => { void run(async () => undefined); }, [run]);

  function add() {
    if (!projectId) setError("请选择综合体。");
    else if (!reason.trim()) setError("请填写理由。");
    else void run(() => api.post(path, { projectId, reason: reason.trim() }));
  }

  return (
    <div data-testid="business-entity-projects">
      {linked ? linked.map((project) => project.name).join("、") || "还没有关联综合体" : null}
      {linked && canAdd ? (
        <div className="admin-form-row">
          <select aria-label="选择综合体" data-testid="business-entity-project-select" value={projectId} onChange={(event) => setProjectId(event.target.value)}>
            <option value="">请选择综合体</option>
            {projects.filter((project) => !linked.some((one) => one.id === project.id)).map((project) => <option key={project.id} value={project.id}>{project.name}</option>)}
          </select>
          <input aria-label="理由" placeholder="理由" data-testid="business-entity-project-reason" value={reason} onChange={(event) => setReason(event.target.value)} />
          <button type="button" data-testid="business-entity-project-add" disabled={busy} onClick={add}>添加综合体</button>
        </div>
      ) : null}
      {error ? <div className="admin-inline-error" data-testid="business-entity-project-error">{error}</div> : null}
    </div>
  );
}
