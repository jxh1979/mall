// 文件版本：V0.02
import React from "react";
import { withBase } from "../../basePath";
import { useAdminAction } from "../hooks/useAdminAction";
import { useAdminResource } from "../hooks/useAdminResource";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps, DividendTaxRateRow } from "../types";

// 第十八批 AX 段第 271 条 271-R2（BSM:1776「其分得的款项按「股息红利」计税，由发放的经营主体代扣个人所得税（安全阈值，全平台统一可配，调整须经财务、
// 税务、法务三审并由顶层平台公司最终确认，出厂默认 20%，须同时配置上下限）」「税率以参数形式配置，不在业务页面硬编码」）：持股分红页的分红代扣个税税率——
// 列出全平台统一的税率版本；提交新税率（税率、上下限、生效起始日期、理由与财务、税务、法务三条线最终审批人）进三审与最高确认。写操作要 finance.dividend.manage。
// 第十八批 DS 段第 697 条 697-R3（DEC-R8-92「不得把本场景硬编码为统一向下截断，也不得以无条件 HALF_UP 替代」；JDS-16～18）：提交新税率须选舍入方式（到分），
// 版本表列舍入方式，出厂版本没填的写「未填（须另报版本）」。第 710 条 710-R2（规矩 48「送审的申请没批的能撤回」；JDS-28、JDS-29、JDS-33；规矩 36）：
// 审批中的版本只有提交人本人或最高权限能撤回（后端 DIVIDEND_TAX_RATE_SUBMITTER_ONLY），别人看到的撤回钮置灰并写明原因；已批准的不能撤回。
type Props = Pick<AdminPageProps, "api" | "user" | "effectivePermissions" | "setActionResult" | "setGlobalError">;

const MANAGE_PERMS = ["finance.dividend.manage"];
// 同 V863 chk_dtrv_status。
const STATUS_LABELS: Record<string, string> = {
  pending_review: "财务、税务、法务审核与最高确认中", approved: "已生效", rejected: "已驳回", withdrawn: "已撤回",
};
// 同 V863 chk_dtrv_rounding（与税率配置同一闭集）。
const ROUNDING_LABELS: Record<string, string> = KEY_VALUE_LABELS.rounding_mode ?? {};
const WITHDRAW_HINT = "只有提交人本人或最高权限能撤回";
const LINES = { finance_review: "财务最终审批人", tax_review: "税务最终审批人", legal_review: "法务最终审批人" } as const;
type LineCode = keyof typeof LINES;
const LINE_CODES = Object.keys(LINES) as LineCode[];
const EMPTY_FORM: Record<"ratePercent" | "minPercent" | "maxPercent" | "roundingMode" | "effectiveFrom" | "reason" | LineCode, string> = {
  ratePercent: "", minPercent: "", maxPercent: "", roundingMode: "", effectiveFrom: "", reason: "", finance_review: "", tax_review: "", legal_review: "",
};
const TEXT = {
  loadFailed: "分红代扣税率读取失败",
  required: "请填写税率、下限、上限、生效起始日期、理由与财务、税务、法务三条线最终审批人。",
  bounds: "税率须在 0～100 之间，且下限 ≤ 税率 ≤ 上限。",
  rounding: "请选择舍入方式。",
};

const percent = (bps?: number | null) => (bps === undefined || bps === null ? "—" : `${(bps / 100).toFixed(bps % 100 === 0 ? 0 : 2)}%`);
const toBps = (text: string) => {
  const value = Number(text);
  return text.trim() === "" || !Number.isFinite(value) || value < 0 || value > 100 ? null : Math.round(value * 100);
};
const nextKey = (prefix: string) => `${prefix}-${Date.now()}`;

/** 结果区只放版本本身。 */
function makeResult(action: string, request: Record<string, unknown>, result: unknown) {
  const row = (result ?? {}) as Partial<DividendTaxRateRow>;
  return { action, idempotencyKey: request.idempotencyKey, result: { id: row.id, rateBps: row.rateBps, effectiveFrom: row.effectiveFrom, status: row.status } };
}

export function FinanceDividendTaxRatePanel({ api, user, effectivePermissions, setActionResult, setGlobalError }: Props) {
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const [rates, setRates] = React.useState<DividendTaxRateRow[]>([]);
  const [form, setForm] = React.useState(EMPTY_FORM);

  const resource = useAdminResource(
    async () => {
      const rows = await api.get<DividendTaxRateRow[]>("/api/v1/finance/dividends/tax-rates");
      setRates(Array.isArray(rows) ? rows : []);
    },
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed },
  );
  const { busyAction, formError, setFormError, runAction } = useAdminAction({
    reload: resource.reload, setGlobalError, setActionResult, makeResult, fallbackMessage: TEXT.loadFailed,
  });

  async function submit() {
    if ([form.ratePercent, form.minPercent, form.maxPercent, form.effectiveFrom, form.reason, ...LINE_CODES.map((code) => form[code])]
      .some((value) => !value.trim())) {
      return setFormError(TEXT.required);
    }
    const rateBps = toBps(form.ratePercent);
    const minBps = toBps(form.minPercent);
    const maxBps = toBps(form.maxPercent);
    if (rateBps === null || minBps === null || maxBps === null || minBps > rateBps || rateBps > maxBps) return setFormError(TEXT.bounds);
    if (!form.roundingMode) return setFormError(TEXT.rounding);
    const request = {
      idempotencyKey: nextKey("dividend-tax-rate"), rateBps, minBps, maxBps, roundingMode: form.roundingMode, effectiveFrom: form.effectiveFrom,
      reason: form.reason.trim(),
      parallelLines: LINE_CODES.map((lineCode) => ({ lineCode, finalApproverId: form[lineCode].trim() })),
    };
    if (await runAction("dividend_tax_rate_submitted", request, () => api.post("/api/v1/finance/dividends/tax-rates", request))) setForm(EMPTY_FORM);
  }

  const canWithdraw = (row: DividendTaxRateRow) => row.createdBy === user.id || isMaster;
  function withdraw(row: DividendTaxRateRow) {
    const request = { idempotencyKey: nextKey("dividend-tax-rate-withdraw") };
    void runAction("dividend_tax_rate_withdrawn", request,
      () => api.post(`/api/v1/finance/dividends/tax-rates/${encodeURIComponent(row.id)}/withdraw`, request));
  }

  const input = (key: keyof typeof EMPTY_FORM, label: string, testId: string, type = "text") => (
    <label>{label}<input data-testid={testId} type={type} value={form[key]} onChange={(event) => setForm({ ...form, [key]: event.target.value })} /></label>
  );

  return (
    <section data-testid="dividend-tax-rate-panel" aria-label="分红代扣个税税率">
      <h3>分红代扣个税税率（全平台统一）</h3>
      <p className="admin-muted-action">个人股东分得的款项按「股息红利」代扣个人所得税，税率全平台统一（出厂 20%）；每期出单按出单当日已生效的版本代扣，代扣金额按该版本所填的舍入方式取到分（按扣缴端口径选，不适用平台统一四舍五入），并把所用版本记在单上，公司股东不代扣。出厂版本没有填舍入方式，财务另报带舍入方式的新版本生效前，分红月度预览与正式单都不出。调整须同时填写上下限、舍入方式与生效起始日期，经财务、税务、法务审核并由顶层平台公司最终确认后生效，此前出的单不变。审批中的版本提交人本人或最高权限可以撤回，审批人那边的复核单一并撤掉；已批准的不能撤回，不要的话另提一版新版本，同一生效起始日会被拒，只能填晚一天的日期。</p>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="dividend-tax-rate-table">
          <thead><tr><th>版本状态</th><th>税率</th><th>上下限</th><th>舍入方式</th><th>生效起始日</th><th>理由</th><th>审批单</th><th>操作</th></tr></thead>
          <tbody>{rates.map((row) => (
            <tr key={row.id} data-testid={`dividend-tax-rate-row-${row.id}`}>
              <td>{STATUS_LABELS[row.status ?? ""] ?? "状态待核实"}</td>
              <td>{percent(row.rateBps)}</td>
              <td>{row.minBps === null || row.minBps === undefined ? "未配" : `${percent(row.minBps)}～${percent(row.maxBps)}`}</td>
              <td>{row.roundingMode ? ROUNDING_LABELS[row.roundingMode] ?? "舍入方式待核实" : "未填（须另报版本）"}</td>
              <td>{row.effectiveFrom ?? "出厂默认（自始有效）"}</td>
              <td>{row.reason ?? "—"}</td>
              <td>{row.reviewId ? <a href={withBase(`/admin/governance/approval-chain?review_id=${encodeURIComponent(row.reviewId)}`)}>查看审批链</a> : "—"}</td>
              <td>{row.status === "pending_review" ? (
                <>
                  <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                    disabled={busyAction !== "" || !canWithdraw(row)} disabledHint={canWithdraw(row) ? undefined : WITHDRAW_HINT}
                    data-testid={`dividend-tax-rate-withdraw-${row.id}`} onClick={() => withdraw(row)}>撤回</PermissionButton>
                  {canWithdraw(row) ? null : <span className="admin-muted-action" data-testid={`dividend-tax-rate-withdraw-hint-${row.id}`}>{WITHDRAW_HINT}</span>}
                </>
              ) : "—"}</td>
            </tr>
          ))}</tbody>
        </table>
      </div>
      <div className="admin-form-row" data-testid="dividend-tax-rate-form">
        {input("ratePercent", "税率（%）", "dividend-tax-rate-percent", "number")}
        {input("minPercent", "下限（%）", "dividend-tax-rate-min", "number")}
        {input("maxPercent", "上限（%）", "dividend-tax-rate-max", "number")}
        <label>舍入方式<select data-testid="dividend-tax-rate-rounding" value={form.roundingMode} onChange={(event) => setForm({ ...form, roundingMode: event.target.value })}>
          <option value="">请选择</option>
          {Object.entries(ROUNDING_LABELS).map(([code, name]) => <option key={code} value={code}>{name}</option>)}
        </select></label>
        {input("effectiveFrom", "生效起始日期", "dividend-tax-rate-from", "date")}
        {input("reason", "理由", "dividend-tax-rate-reason")}
        {LINE_CODES.map((code) => <React.Fragment key={code}>{input(code, LINES[code], `dividend-tax-rate-${code}`)}</React.Fragment>)}
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS} disabled={busyAction !== ""}
          data-testid="dividend-tax-rate-submit" onClick={() => void submit()}>提交新税率</PermissionButton>
      </div>
      {formError ? <p role="alert" className="admin-inline-error" data-testid="dividend-tax-rate-error">{formError}</p> : null}
    </section>
  );
}
