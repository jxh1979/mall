// 文件版本：V0.08
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps } from "../types";
import { PoolOverflowApply, PoolOverflowStatus, person, poolOverflowOf, poolOverflowSaved, type PoolOverflowSaved, type PoolOverflowTarget } from "./retro/PoolOverflowApply";
import { PASSED_RESUBMIT, effectiveTimingText, type EffectiveTiming } from "./effectiveTiming";
import { useScopeBusinessDate } from "../hooks/useScopeBusinessDate";

// 内部结算价目录（内部结算 SKU 目录，ADM-STL-003）—— 批10/E（V379/V380），业务 HTML「内部结算价目录」节。
// 平台所有内部结算价集中在这里维护，是成本侧唯一真源、唯一可改价处：
//   条目硬绑提供商家（业态随商家带出）+ 归入品类，商家/业态/品类三维筛选；
//   新建/改价先落草案 → 对应域主管公司的他人复核转正 → 只对之后的核销/结算生效，转正同时同步四处业务快照；
//   第十八批 BA 段第 355 条 355-R1（BSM:521「必须填写生效起始日期……按指定日期生效，不即改即生效」）：每个版本填生效起始日期，批准后待生效，
//   到日（按营业日）由系统转正并同步业务快照；第十八批 DR 段第 622 条 622-R2、622-R4：可填当天，填当天的批准即生效；
//   第十八批 AW 段 291-R2（ENUM:54「实际提供商品或服务的主体提交」）：提交单列 settlement.internal_price.submit，转正、下线仍为结算配置维护码；
//   核销/结算发生时当时价固化到流水，此后改价不影响已发生的账；条目可下线归档，不影响历史引用。
// 敏感：内部结算价仅授权后台人员可见（读端权限闸在后端，无权限直接 403）。
// HP-P01：提供方可为经营主体（城市项目公司经营停车，品类 parking_credit「停车抵免（每小时）」），提供商家与提供主体二选一。
const BASE = "/api/v1/settlement/config";
const MANAGE = ["settlement.config.manage"];
const SUBMIT = ["settlement.internal_price.submit"];
// 第十八批 DS 段第 729 条 729-R3（R1 修复意见 2、6、7；规矩 36 事先知道必被拒的先变灰）：草案只有起草人本人或最高权限能撤回（同结算配置中心待复核队列）。
const WITHDRAW_HINT = "只有起草人本人或最高权限能撤回";

type CatalogRow = {
  id: string;
  itemCode: string;
  merchantId?: string | null;
  providerEntityId?: string | null;
  businessFormat?: string | null;
  category: string;
  itemName: string;
  priceCent: number;
  // 第十八批 DH 段第 395 条 E1P-R3（追-172）：每份件数（空＝1）。
  packQuantity?: number | null;
  status: string;
  isDraft: boolean;
  updatedBy?: string | null;
  // 第十八批第 733 条（规矩 40）：起草人姓名，只有待复核草案带。
  updatedByName?: string | null;
  updatedAt?: string | null;
  effectiveFrom?: string | null;
  // 第十八批 DR 段第 622 条 622-R5：待复核草案按提供方当前营业日的生效时机，其余行为空。
  effectiveTiming?: EffectiveTiming | null;
};

const FORMAT_LABELS: Record<string, string> = {
  bar: "酒吧",
  catering: "餐饮",
  retail: "零售",
  amusement: "游乐",
  other: "其他",
};

function yuan(cent: number | null | undefined): string {
  if (cent === null || cent === undefined) return "—";
  return (cent / 100).toFixed(2);
}

type Form = { itemCode: string; merchantId: string; entityId: string; category: string; itemName: string; priceYuan: string; packQuantity: string; effectiveFrom: string };
const EMPTY_FORM: Form = { itemCode: "", merchantId: "", entityId: "", category: "", itemName: "", priceYuan: "", packQuantity: "", effectiveFrom: "" };
const provider = (row: CatalogRow) => row.merchantId ?? row.providerEntityId ?? "—";

export function InternalPriceCatalogPage({ api, user, setActionResult, setGlobalError, effectivePermissions, reportViewedObjects }: AdminPageProps) {
  const [rows, setRows] = React.useState<CatalogRow[]>([]);
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => reportViewedObjects?.("internal_price_item", rows), [rows, reportViewedObjects]);
  const [loading, setLoading] = React.useState(true);
  const [error, setError] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState<string | null>(null);

  // 三维筛选：商家（硬绑定）/ 业态（随商家带出）/ 品类（独立标签）；含归档档查看开关。
  const [filterMerchant, setFilterMerchant] = React.useState("");
  const [filterFormat, setFilterFormat] = React.useState("");
  const [filterCategory, setFilterCategory] = React.useState("");
  const [showArchived, setShowArchived] = React.useState(false);

  const [form, setForm] = React.useState<Form>(EMPTY_FORM);
  const [formError, setFormError] = React.useState<string | null>(null);
  const [archiveReason, setArchiveReason] = React.useState<Record<string, string>>({});
  // 第十八批 DP 段第 512 条 512-R4（2026-12-10 18DP 控制席判定第 1、4 点）：发起处响应带超池明细、生效那一步 409 PASS_POOL_OVERFLOW 时当场给「提交超池审批申请」。
  const [overflow, setOverflow] = React.useState<PoolOverflowTarget | null>(null);
  // R1 修复（意见 4）：申请块提交或撤回后，草案行的超池审批状态随这个序号重读。
  const [poolNonce, setPoolNonce] = React.useState(0);
  // 第十八批 DR 段第 622 条 622-R7：日期框最早可选提供方当前营业日（商户按该商户，主体提供的按平台默认营业日）。
  const minDate = useScopeBusinessDate(api, null, form.merchantId.trim() || null, true);
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";

  const load = React.useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const params = new URLSearchParams();
      params.set("include_drafts", "true");
      if (showArchived) params.set("include_archived", "true");
      if (filterMerchant.trim()) params.set("merchant_id", filterMerchant.trim());
      if (filterFormat) params.set("business_format", filterFormat);
      if (filterCategory.trim()) params.set("category", filterCategory.trim());
      const data = await api.get<CatalogRow[]>(`${BASE}/internal-price-items?${params.toString()}`);
      setRows(Array.isArray(data) ? data : []);
    } catch (loadError) {
      setError(loadError instanceof Error ? loadError.message : "目录加载失败");
    } finally {
      setLoading(false);
    }
  }, [api, filterMerchant, filterFormat, filterCategory, showArchived]);

  React.useEffect(() => {
    void load();
  }, [load]);

  const drafts = rows.filter((row) => row.isDraft && row.status === "active");
  const actives = rows.filter((row) => !row.isDraft);

  async function submitDraft() {
    setFormError(null);
    const merchantId = form.merchantId.trim();
    const entityId = form.entityId.trim();
    const category = form.category.trim();
    const itemName = form.itemName.trim();
    const priceYuan = form.priceYuan.trim();
    const effectiveFrom = form.effectiveFrom.trim();
    if (merchantId && entityId) {
      setFormError("提供商家与提供主体二选一（商户提供的填商家，城市项目公司等经营主体提供的填主体）");
      return;
    }
    if (!(merchantId || entityId) || !category || !itemName || !priceYuan || !effectiveFrom) {
      setFormError("提供方、品类、条目名称、内部结算价、生效起始日期都必填（条目编码留空=新建）");
      return;
    }
    const priceCent = Math.round(Number(priceYuan) * 100);
    if (!Number.isFinite(priceCent) || priceCent < 0) {
      setFormError("内部结算价必须为非负数字（0=商户让利型合法价）");
      return;
    }
    // E1P-R3：每份件数填了须为大于 0 的整数；不填＝新建按 1、已有条目沿用（后端判）。
    const pack = form.packQuantity.trim();
    if (pack && !(Number.isInteger(Number(pack)) && Number(pack) > 0)) {
      setFormError("每份件数须为大于 0 的整数");
      return;
    }
    setBusy("save");
    try {
      const saved = await api.post<{ itemCode: string } & PoolOverflowSaved>(`${BASE}/internal-price-item`, {
        idempotencyKey: `ipc-${Date.now()}`,
        itemCode: form.itemCode.trim() || null,
        merchantId: merchantId || null,
        providerEntityId: entityId || null,
        category,
        itemName,
        priceCent,
        packQuantity: pack ? Number(pack) : null,
        effectiveFrom,
      });
      setActionResult({ action: "internal_price_item_draft_saved", itemCode: saved.itemCode });
      setOverflow(poolOverflowSaved(saved, "internal_price_item"));
      setForm(EMPTY_FORM);
      await load();
    } catch (submitError) {
      const message = submitError instanceof Error ? submitError.message : "草案保存失败";
      setFormError(message);
      setGlobalError(message);
    } finally {
      setBusy(null);
    }
  }

  async function activate(row: CatalogRow) {
    setBusy(row.id);
    setOverflow(null);
    try {
      await api.post(`${BASE}/internal_price_item/${row.id}/activate`);
      setActionResult({ action: "internal_price_item_activated", itemCode: row.itemCode });
      await load();
    } catch (activateError) {
      setOverflow(poolOverflowOf(activateError, "internal_price_item", row.id));
      setGlobalError(activateError instanceof Error ? activateError.message : "复核转正失败");
    } finally {
      setBusy(null);
    }
  }

  async function archive(row: CatalogRow) {
    const reason = (archiveReason[row.id] ?? "").trim();
    if (!reason) {
      setGlobalError("下线归档必须填写理由（软删留库，可追溯）");
      return;
    }
    setBusy(row.id);
    try {
      await api.post(`${BASE}/internal_price_item/${row.id}/archive`, {
        idempotencyKey: `ipc-arch-${Date.now()}`,
        archiveReason: reason,
      });
      setActionResult({ action: "internal_price_item_archived", itemCode: row.itemCode });
      await load();
    } catch (archiveError) {
      setGlobalError(archiveError instanceof Error ? archiveError.message : "下线归档失败");
    } finally {
      setBusy(null);
    }
  }

  // 第十八批 DS 段第 729 条 729-R3（R1 修复意见 2、6、7；规矩 48「申请人自己撤回」；JDS-28、JDS-31）：内部结算价草案由提供方起草，起草人本人或最高权限在本页
  // 撤回自己没批的草案（后端按提交码放行、只带幂等键），挂着的超池审批申请一并撤掉。
  async function withdraw(row: CatalogRow) {
    setBusy(row.id);
    setOverflow(null);
    try {
      await api.post(`${BASE}/internal_price_item/${row.id}/withdraw`, { idempotencyKey: `ipc-wd-${Date.now()}` });
      setPoolNonce((n) => n + 1);
      await load();
    } catch (withdrawError) {
      setGlobalError(withdrawError instanceof Error ? withdrawError.message : "草案撤回失败");
    } finally {
      setBusy(null);
    }
  }
  const canWithdraw = (row: CatalogRow) => row.updatedBy === user.id || isMaster;

  return (
    <section className="admin-page" data-testid="internal-price-catalog-page">
      <AdminPageHeader
        title="内部结算价目录（按商品规格逐项建目录）"
        description="平台所有内部结算价集中在本目录维护，是成本侧唯一真源、唯一可改价处：条目必须绑定提供它的商家（业态随商家带出）并归入品类，商家/业态/品类三维可筛。酒吧商品、酒吧套餐、票务权益模板、券在各自页面引用条目编码即可复用；新建/改价先存草案，须由具备高敏权限的他人复核转正后自所填生效起始日期（按营业日）起对之后的核销/结算生效；核销/结算发生时当时价固化到该笔流水，此后目录价怎么变都不影响已发生的账。条目可下线归档，不影响历史引用。"
      />

      <div className="admin-inline-form" data-testid="ipc-filters">
        <label><span>提供商家</span><input data-testid="ipc-filter-merchant" value={filterMerchant} onChange={(e) => setFilterMerchant(e.target.value)} placeholder="商户编号" /></label>
        <label><span>业态（随商家带出）</span>
          <select data-testid="ipc-filter-format" value={filterFormat} onChange={(e) => setFilterFormat(e.target.value)}>
            <option value="">全部业态</option>
            {Object.entries(FORMAT_LABELS).map(([code, label]) => <option key={code} value={code}>{label}</option>)}
          </select>
        </label>
        <label><span>品类</span><input data-testid="ipc-filter-category" value={filterCategory} onChange={(e) => setFilterCategory(e.target.value)} placeholder="如 spirit / combo / dining" /></label>
        <label className="admin-inline-check"><input type="checkbox" checked={showArchived} onChange={(e) => setShowArchived(e.target.checked)} />显示已归档</label>
      </div>

      <h3>新建条目 / 对既有条目改价（先落草案）</h3>
      <p style={{ color: "var(--adm-text-3)", fontSize: 13 }}>
        条目编码留空＝新建（保存后返回编码，业务页「就地新建」拿它建立引用）；填既有编码＝对该条目改价/改名/改类。
        草案不生效：须由对应域主管公司的另一位人员在下方草案队列「复核转正」，自所填生效起始日期（按营业日，可填今天；填今天的批准后立即生效）起对之后的核销/结算生效，届时系统把四处业务快照同步为新价。绑定商户不可更改——要换提供方请新建条目。
        一份几件写清楚：券一张领几件，就必须引用几件装的价目。
      </p>
      <div className="admin-inline-form" data-testid="ipc-create-form">
        <label><span>条目编码（留空=新建）</span><input data-testid="ipc-form-code" value={form.itemCode} onChange={(e) => setForm({ ...form, itemCode: e.target.value })} /></label>
        <label><span>提供商家</span><input data-testid="ipc-form-merchant" value={form.merchantId} onChange={(e) => setForm({ ...form, merchantId: e.target.value })} placeholder="商户编号" /></label>
        <label><span>或提供主体</span><input data-testid="ipc-form-entity" value={form.entityId} onChange={(e) => setForm({ ...form, entityId: e.target.value })} placeholder="经营主体编号（如城市项目公司）" /></label>
        <label><span>品类</span><input data-testid="ipc-form-category" value={form.category} onChange={(e) => setForm({ ...form, category: e.target.value })} placeholder="如 spirit / combo / dining" /></label>
        <label><span>条目名称</span><input data-testid="ipc-form-name" value={form.itemName} onChange={(e) => setForm({ ...form, itemName: e.target.value })} /></label>
        <label><span>内部结算价（元）</span><input data-testid="ipc-form-price" inputMode="decimal" value={form.priceYuan} onChange={(e) => setForm({ ...form, priceYuan: e.target.value })} placeholder="0=商户让利型" /></label>
        <label><span>每份件数</span><input data-testid="ipc-form-pack" inputMode="numeric" value={form.packQuantity} onChange={(e) => setForm({ ...form, packQuantity: e.target.value })} placeholder="不填＝1；已有条目不填＝沿用" /></label>
        <label><span>生效起始日期</span><input data-testid="ipc-form-effective-from" type="date" min={minDate} value={form.effectiveFrom} onChange={(e) => setForm({ ...form, effectiveFrom: e.target.value })} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={SUBMIT} data-testid="ipc-form-submit" disabled={busy === "save"} onClick={() => void submitDraft()}>
          保存草案
        </PermissionButton>
      </div>
      {formError ? <p className="admin-error" data-testid="ipc-form-error">{formError}</p> : null}
      {/* 控制席判定第 2 点：商户人员起草的照样看到超池提示，申请入口对他置灰并写原因，由平台的转正审批人提。 */}
      {overflow ? <PoolOverflowApply api={api} effectivePermissions={effectivePermissions} user={user} target={overflow}
        permissions={overflow.lines ? SUBMIT : MANAGE} blockedReason={user.merchantId ? "超池审批申请须由平台人员提交" : undefined}
        onChanged={() => setPoolNonce((n) => n + 1)} /> : null}

      <AdminDataState loading={loading} error={error} onRetry={() => void load()}>
        <h3>草案复核队列（{drafts.length}）</h3>
        <p style={{ color: "var(--adm-text-3)", fontSize: 13 }}>草案本身不生效；不能自行转正自己起草的改动，须对应域主管公司的另一位人员复核批准。</p>
        <table className="admin-table" data-testid="ipc-draft-table">
          <thead><tr><th>条目编码</th><th>提供商家</th><th>业态</th><th>品类</th><th>名称</th><th>每份件数</th><th>草案价（元）</th><th>生效起始日期</th><th>起草人</th><th>操作</th></tr></thead>
          <tbody>
            {drafts.length === 0 ? (
              <tr><td colSpan={10} data-testid="ipc-draft-empty">暂无待复核草案</td></tr>
            ) : drafts.map((row) => (
              <tr key={row.id} data-testid={`ipc-draft-${row.itemCode}`}>
                <td>{row.itemCode}</td>
                <td>{provider(row)}</td>
                <td>{FORMAT_LABELS[row.businessFormat ?? ""] ?? row.businessFormat ?? "—"}</td>
                <td>{row.category}</td>
                <td>{row.itemName}</td>
                <td className="admin-num">{row.packQuantity ?? 1}</td>
                <td className="admin-num">¥{yuan(row.priceCent)}</td>
                <td>
                  {row.effectiveFrom ?? "—"}
                  {row.effectiveTiming ? <div data-testid={`ipc-draft-timing-${row.itemCode}`}>{effectiveTimingText(row.effectiveTiming, row.effectiveFrom)}</div> : null}
                </td>
                <td>{person(row.updatedByName, row.updatedBy)}</td>
                <td>
                  <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`ipc-activate-${row.itemCode}`}
                    disabled={busy === row.id || row.effectiveTiming === "passed"} disabledHint={row.effectiveTiming === "passed" ? PASSED_RESUBMIT : undefined}
                    onClick={() => void activate(row)}>
                    复核转正
                  </PermissionButton>
                  <PermissionButton permissionsState={effectivePermissions} permissions={SUBMIT} data-testid={`ipc-withdraw-${row.itemCode}`}
                    disabled={busy === row.id || !canWithdraw(row)} disabledHint={canWithdraw(row) ? undefined : WITHDRAW_HINT}
                    onClick={() => void withdraw(row)}>
                    撤回
                  </PermissionButton>
                  {canWithdraw(row) ? null : <span className="admin-muted-action" data-testid={`ipc-withdraw-hint-${row.itemCode}`}>{WITHDRAW_HINT}</span>}
                  <PoolOverflowStatus api={api} changeType="internal_price_item" changeId={row.id} nonce={poolNonce} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>

        <h3>生效条目（{actives.filter((row) => row.status === "active").length}）</h3>
        <table className="admin-table" data-testid="ipc-active-table">
          <thead><tr><th>条目编码</th><th>提供商家</th><th>业态</th><th>品类</th><th>名称</th><th>每份件数</th><th>生效价（元）</th><th>状态</th><th>下线归档</th></tr></thead>
          <tbody>
            {actives.length === 0 ? (
              <tr><td colSpan={9} data-testid="ipc-active-empty">目录暂无条目：新建条目或在业务页「就地新建」后，这里就是全平台内部结算价的唯一真源。</td></tr>
            ) : actives.map((row) => (
              <tr key={row.id} data-testid={`ipc-active-${row.itemCode}`}>
                <td>{row.itemCode}</td>
                <td>{provider(row)}</td>
                <td>{FORMAT_LABELS[row.businessFormat ?? ""] ?? row.businessFormat ?? "—"}</td>
                <td>{row.category}</td>
                <td>{row.itemName}</td>
                <td className="admin-num">{row.packQuantity ?? 1}</td>
                <td className="admin-num" data-testid={`ipc-price-${row.itemCode}`}>¥{yuan(row.priceCent)}</td>
                <td>{row.status === "active" ? "生效中" : row.status === "scheduled" ? `待生效（自 ${row.effectiveFrom ?? "—"} 起）` : "已下线（历史留档）"}</td>
                <td>
                  {row.status === "active" ? (
                    <span className="admin-form-row">
                      <input data-testid={`ipc-archive-reason-${row.itemCode}`} value={archiveReason[row.id] ?? ""} placeholder="下线理由（必填）" onChange={(e) => setArchiveReason({ ...archiveReason, [row.id]: e.target.value })} />
                      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`ipc-archive-${row.itemCode}`} disabled={busy === row.id} onClick={() => void archive(row)}>
                        下线归档
                      </PermissionButton>
                    </span>
                  ) : "—"}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </AdminDataState>
    </section>
  );
}
