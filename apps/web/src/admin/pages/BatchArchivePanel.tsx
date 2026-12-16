// 文件版本：V0.02
import React from "react";
import { cnDate } from "../components/RowDetailDrawer";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { PermissionButton } from "../security/Can";
import { hasPermissions } from "../security/PermissionGate";
import type { AdminApiClient, EffectivePermissionsState, GovernanceProjectRow } from "../types";

// 第十八批 CY 段第 454 条 454-R3（BSM:569「逐条存档属日常操作，不用审批；但一次性存档超过后台配置条数的，或整店、整类存档的，须经审批后执行
// （业务参数，按综合体可配，须同时配置上下限）」）：已存档内容页的「批量存档」块。分类取已存档内容页的分类登记里 BSM:567、577 点名的十类，
// 存档权限即该类恢复码（与后端同码），只列持该码的；提交后不超本综合体上限的当场存档，超上限、整店、整类走审批，批准后由本人在
// 「我的批量存档申请」里执行；持 governance.project.view 的可看、持 governance.project.manage 的可设一次性存档条数上限（J454-04、J454-27）（值与上下限同填）。

type Row = Record<string, unknown> & { id: string };
type Category = { key: string; label: string; restore: string[]; load: (api: AdminApiClient) => Promise<Row[]> };
type BatchRow = {
  id: string; kind: string; itemCount: number; wholeStoreId?: string | null; wholeKind?: boolean; reason?: string; status: string;
  reviewId?: string | null; createdAt?: string | null; summary?: string | null; rejectComment?: string | null;
};
type Limit = { configured: boolean; limitCount?: number | null; limitMin?: number | null; limitMax?: number | null };

/** 已存档内容页分类 → 批量存档分类码（后端 BatchArchiveService 十类）。 */
const KIND_OF: Record<string, string> = {
  merchants: "merchant", "ticket-types": "ticket_type", "price-rules": "price_rule", "bar-categories": "bar_category",
  "bar-products": "bar_product", "bar-combos": "bar_combo", "staff-profiles": "staff_profile", "facility-equipment": "facility_equipment",
  "merchant-work-orders": "merchant_work_order", "bar-reservations": "bar_reservation",
};
const MANAGE = ["governance.project.manage"];
const VIEW = ["governance.project.view"];
const BATCHES = "/api/v1/ops/batch-archives";
const EMPTY_FORM = { count: "", min: "", max: "" };

type Props = {
  api: AdminApiClient;
  effectivePermissions: EffectivePermissionsState;
  setGlobalError: (value: string | null) => void;
  categories: Category[];
  nameOf: (row: Row) => string;
  /** 当场存档或执行成功后重读所在页的已存档表。 */
  onArchived?: () => void;
};

const errorText = (cause: unknown, fallback: string) => (cause instanceof Error && cause.message) || fallback;
const numberOrNull = (value: string) => (value.trim() === "" ? null : Number(value));
const limitPath = (project: string) => `/api/v1/ops/batch-archive-limits/${encodeURIComponent(project)}`;

export function BatchArchivePanel({ api, effectivePermissions, setGlobalError, categories, nameOf, onArchived }: Props) {
  const kinds = React.useMemo(
    () => categories.filter((item) => KIND_OF[item.key] && hasPermissions(effectivePermissions, item.restore)),
    [categories, effectivePermissions],
  );
  const canManage = hasPermissions(effectivePermissions, MANAGE);
  const canViewLimit = hasPermissions(effectivePermissions, VIEW);
  const shown = kinds.length > 0 || canViewLimit;
  const [selected, setSelected] = React.useState("");
  const category = kinds.find((item) => item.key === selected) ?? kinds[0];
  const [rows, setRows] = React.useState<Row[]>([]);
  const [checked, setChecked] = React.useState<string[]>([]);
  const [reason, setReason] = React.useState("");
  const [approver, setApprover] = React.useState("");
  const [result, setResult] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [mine, setMine] = React.useState<BatchRow[]>([]);
  const [projects, setProjects] = React.useState<GovernanceProjectRow[]>([]);
  const [project, setProject] = React.useState("");
  const [limit, setLimit] = React.useState<Limit | null>(null);
  const [form, setForm] = React.useState(EMPTY_FORM);

  // 只认最新一次读取：切分类后旧请求晚到不盖住当前分类。
  const loadSeq = React.useRef(0);
  const loadRows = React.useCallback(async () => {
    if (!category) return;
    const seq = ++loadSeq.current;
    setChecked([]);
    let list: Row[] = [];
    try {
      // 第十八批 DT 段第 721 条（规矩 65；规矩 36）：域公司只读看得到的本域商户员工（read_only）不能存档，不进候选。
      list = (await category.load(api)).filter((row) => !row.archivedAt && !row.readOnly);
    } catch (cause) {
      if (seq === loadSeq.current) setGlobalError(errorText(cause, "读取可存档对象失败"));
    }
    if (seq === loadSeq.current) setRows(list);
  }, [api, category, setGlobalError]);
  const loadMine = React.useCallback(() => {
    if (!shown) return;
    api.get<BatchRow[]>(BATCHES).then((list) => setMine(Array.isArray(list) ? list : [])).catch(() => setMine([]));
  }, [api, shown]);

  React.useEffect(() => { void loadRows(); }, [loadRows]);
  React.useEffect(loadMine, [loadMine]);
  React.useEffect(() => {
    if (!canViewLimit) return;
    api.get<GovernanceProjectRow[]>("/api/v1/platform/projects").then((list) => {
      const rows = Array.isArray(list) ? list : [];
      setProjects(rows);
      setProject((current) => current || rows[0]?.id || "");
    }).catch(() => setProjects([]));
  }, [api, canViewLimit]);
  React.useEffect(() => {
    if (!canViewLimit || !project) return;
    api.get<Limit>(limitPath(project)).then((value) => {
      setLimit(value);
      setForm(value.configured ? { count: String(value.limitCount), min: String(value.limitMin), max: String(value.limitMax) } : EMPTY_FORM);
    }).catch(() => setLimit(null));
  }, [api, canViewLimit, project]);

  if (!shown) return null;

  const categoryOf = (kind: string) => categories.find((item) => KIND_OF[item.key] === kind);
  const allChecked = rows.length > 0 && checked.length === rows.length;
  const toggle = (id: string) => setChecked((current) => (current.includes(id) ? current.filter((item) => item !== id) : [...current, id]));

  async function submit() {
    if (!category) return;
    if (checked.length === 0) { setGlobalError("请先勾选要存档的对象"); return; }
    if (!reason.trim()) { setGlobalError("存档理由不能为空"); return; }
    setBusy(true);
    setResult("");
    try {
      const body: Record<string, unknown> = { kind: KIND_OF[category.key], itemIds: checked, reason: reason.trim() };
      if (approver.trim()) body.finalApproverId = approver.trim();
      const saved = await api.post<BatchRow>(BATCHES, body);
      setResult(saved.status === "executed" ? `已存档 ${saved.itemCount} 条`
        : `已提交审批（审批单号 ${saved.reviewId ?? "—"}），批准后在下方「我的批量存档申请」点「执行」`);
      setReason("");
      setApprover("");
      await loadRows();
      loadMine();
      if (saved.status === "executed") onArchived?.();
    } catch (cause) {
      setGlobalError(errorText(cause, "批量存档失败"));
    } finally {
      setBusy(false);
    }
  }

  async function execute(row: BatchRow) {
    setBusy(true);
    try {
      const saved = await api.post<BatchRow>(`${BATCHES}/${encodeURIComponent(row.id)}/execute`, {});
      setResult(`已存档 ${saved.itemCount} 条`);
      await loadRows();
      loadMine();
      onArchived?.();
    } catch (cause) {
      setGlobalError(errorText(cause, "执行批量存档失败"));
    } finally {
      setBusy(false);
    }
  }

  // 第十八批裁决 104 第 3 题（J454-19）：待审批的申请人自己撤回，审批人那边的单子由后端一并撤掉；撤回不动任何对象，只重读「我的申请」。
  async function withdraw(row: BatchRow) {
    setBusy(true);
    try {
      await api.post<BatchRow>(`${BATCHES}/${encodeURIComponent(row.id)}/withdraw`, {});
      loadMine();
    } catch (cause) {
      setGlobalError(errorText(cause, "撤回失败"));
    } finally {
      setBusy(false);
    }
  }

  async function saveLimit() {
    try {
      setLimit(await api.put<Limit>(limitPath(project),
        { limitCount: numberOrNull(form.count), limitMin: numberOrNull(form.min), limitMax: numberOrNull(form.max) }));
    } catch (cause) {
      setGlobalError(errorText(cause, "保存一次性存档条数上限失败"));
    }
  }

  return (
    <section data-testid="batch-archive-panel">
      <h3>批量存档</h3>
      <p className="admin-muted-action">逐条存档不用审批；一次存档超过本综合体配置条数，或整店、整类存档，须经审批，批准后由申请人在「我的批量存档申请」里点「执行」。</p>
      {category ? (
        <>
          <div className="admin-form-grid">
            <label>分类
              <select data-testid="batch-archive-kind" value={category.key} onChange={(event) => setSelected(event.target.value)}>
                {kinds.map((item) => <option key={item.key} value={item.key}>{item.label}</option>)}
              </select>
            </label>
            <label>存档理由<input data-testid="batch-archive-reason" value={reason} onChange={(event) => setReason(event.target.value)} /></label>
            <label>最终审批人<input data-testid="batch-archive-approver" placeholder="最终审批人编号（可空）" value={approver} onChange={(event) => setApprover(event.target.value)} /></label>
          </div>
          <table className="admin-table" data-testid="batch-archive-table">
            <thead><tr>
              <th><input type="checkbox" aria-label="全选" data-testid="batch-archive-check-all" checked={allChecked} onChange={() => setChecked(allChecked ? [] : rows.map((row) => row.id))} /></th>
              <th>名称</th><th>编号</th>
            </tr></thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.id} data-testid={`batch-archive-row-${row.id}`}>
                  <td><input type="checkbox" aria-label={`勾选 ${row.id}`} data-testid={`batch-archive-check-${row.id}`} checked={checked.includes(row.id)} onChange={() => toggle(row.id)} /></td>
                  <td>{nameOf(row)}</td>
                  <td>{row.id}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <PermissionButton permissionsState={effectivePermissions} permissions={category.restore} disabled={busy} data-testid="batch-archive-submit"
            onClick={() => void submit()}>提交批量存档（已选 {checked.length} 条）</PermissionButton>
          {result ? <p data-testid="batch-archive-result">{result}</p> : null}
        </>
      ) : null}
      <h4>我的批量存档申请</h4>
      <table className="admin-table" data-testid="batch-archive-requests">
        <thead><tr><th>分类</th><th>摘要</th><th>条数</th><th>整店／整类</th><th>理由</th><th>审批单号</th><th>状态</th><th>提交时间</th><th>操作</th></tr></thead>
        <tbody>
          {mine.length === 0 ? <tr><td colSpan={9}>暂无申请</td></tr> : mine.map((row) => (
            <tr key={row.id} data-testid={`batch-archive-request-${row.id}`}>
              <td>{categoryOf(row.kind)?.label ?? "其他"}</td>
              <td>{row.summary || "—"}</td>
              <td>{row.itemCount}</td>
              <td>{[row.wholeStoreId ? "整店" : "", row.wholeKind ? "整类" : ""].filter(Boolean).join("、") || "—"}</td>
              <td>{row.reason || "—"}</td>
              <td>{row.reviewId || "—"}</td>
              <td>{row.status === "approved" ? "已通过，待执行"
                : row.status === "rejected" ? `已驳回，驳回意见：${row.rejectComment ?? ""}` : formatBusinessStatus(row.status)}</td>
              <td>{cnDate(row.createdAt ?? null)}</td>
              <td>{row.status === "approved" ? (
                <PermissionButton permissionsState={effectivePermissions} permissions={categoryOf(row.kind)?.restore ?? []} disabled={busy}
                  data-testid={`batch-archive-execute-${row.id}`} onClick={() => void execute(row)}>执行</PermissionButton>
              ) : row.status === "pending_approval" ? (
                <PermissionButton permissionsState={effectivePermissions} permissions={categoryOf(row.kind)?.restore ?? []} disabled={busy}
                  data-testid={`batch-archive-withdraw-${row.id}`} onClick={() => void withdraw(row)}>撤回</PermissionButton>
              ) : "—"}</td>
            </tr>
          ))}
        </tbody>
      </table>
      {canViewLimit ? (
        <div data-testid="batch-archive-limit-form">
          <h4>一次性存档条数上限</h4>
          <div className="admin-form-grid">
            <label>综合体
              <select data-testid="batch-archive-limit-project" value={project} onChange={(event) => setProject(event.target.value)}>
                {projects.map((item) => <option key={item.id} value={item.id}>{item.name || item.id}</option>)}
              </select>
            </label>
            {canManage ? (
              <>
                <label>上限值<input type="number" min="1" data-testid="batch-archive-limit-count" value={form.count} onChange={(event) => { const value = event.target.value; setForm((current) => ({ ...current, count: value })); }} /></label>
                <label>下限<input type="number" min="1" data-testid="batch-archive-limit-min" value={form.min} onChange={(event) => { const value = event.target.value; setForm((current) => ({ ...current, min: value })); }} /></label>
                <label>上限<input type="number" min="1" data-testid="batch-archive-limit-max" value={form.max} onChange={(event) => { const value = event.target.value; setForm((current) => ({ ...current, max: value })); }} /></label>
                <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={!project} data-testid="batch-archive-limit-save"
                  onClick={() => void saveLimit()}>保存条数上限</PermissionButton>
              </>
            ) : null}
          </div>
          <p data-testid="batch-archive-limit-state">{limit === null ? "—" : limit.configured
            ? `已配置：一次最多 ${limit.limitCount} 条（下限 ${limit.limitMin}、上限 ${limit.limitMax}），超过即须审批`
            : "未配置：一次多于 1 条即须审批"}</p>
        </div>
      ) : null}
    </section>
  );
}
