// 文件版本：V0.01
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { BarVenueSelect } from "../components/BarVenueSelect";
import { FormModal } from "../components/FormModal";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { useAdminResource } from "../hooks/useAdminResource";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { Can } from "../security/Can";
import type { AdminPageProps } from "../types";

// 第 1058 条 1058-R4（BSM「上线前必须指定的工作」：「订台定金规则」；BSM:1063「客人自助订台必须支付定金」「定金按固定额或按低消比例计，取消按时限退还或没收」）。
const MANAGE = ["bar.deposit_rule.manage"];
const TABLE_TYPES = KEY_VALUE_LABELS.table_type ?? {};
const BLANK = { scope: "bar", mode: "fixed", amount: "", minutes: "" };

type DepositRule = {
  id: string; scopeType: string; scopeId: string; mode: string; fixedAmountCent?: number | null; ratioBps?: number | null; cancelFreeBeforeMinutes: number;
};
type Props = Pick<AdminPageProps, "api" | "user" | "setGlobalError" | "effectivePermissions">;

const scopeName = (rule: DepositRule) => rule.scopeType === "bar" ? "全店" : TABLE_TYPES[rule.scopeId] ?? "其他台型";
const stopped = (rule: DepositRule) => !(rule.fixedAmountCent || rule.ratioBps);

export function BarDepositRulesSection(props: Props) {
  const [barId, setBarId] = React.useState("");
  return (
    <section data-testid="bar-deposit-rules">
      <h3>定金规则</h3>
      <p className="admin-muted-action">客人自助订台必须付定金：没有规则或已停用的，客人不能自助订台。员工代客订台不收定金。</p>
      <div className="admin-form-row">
        <label>酒吧<BarVenueSelect api={props.api} testId="bar-deposit-rules-bar" value={barId} onChange={setBarId} setGlobalError={props.setGlobalError} merchantId={props.user.merchantId} /></label>
      </div>
      {barId ? <BarDepositRules key={barId} {...props} barId={barId} /> : null}
    </section>
  );
}

function BarDepositRules({ api, setGlobalError, effectivePermissions, barId }: Props & { barId: string }) {
  const [rules, setRules] = React.useState<DepositRule[] | null>(null);
  const [form, setForm] = React.useState<typeof BLANK | null>(null);
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const { loading, error: loadError, reload } = useAdminResource(
    async () => setRules(await api.get<DepositRule[]>(`/api/v1/bar/deposit-rules?bar_id=${encodeURIComponent(barId)}`)),
    { onStart: () => setGlobalError(null), onError: setGlobalError, fallbackMessage: "定金规则读取失败" });
  const set = (patch: Partial<typeof BLANK>) => setForm((current) => current && { ...current, ...patch });

  async function save(body: Record<string, unknown>) {
    setBusy(true);
    setError("");
    setGlobalError(null);
    try {
      await api.post("/api/v1/bar/deposit-rules", { barId, ...body });
      setForm(null);
      await reload();
    } catch (e) {
      const message = e instanceof Error ? e.message : "定金规则保存失败";
      if (form) setError(message);
      else setGlobalError(message);
    } finally {
      setBusy(false);
    }
  }

  function submit() {
    if (!form) return;
    const whole = form.scope === "bar";
    const value = Math.round(Number(form.amount) * 100);
    void save({
      scopeType: whole ? "bar" : "table_type", scopeId: whole ? barId : form.scope, mode: form.mode,
      ...(form.mode === "fixed" ? { fixedAmountCent: value } : { ratioBps: value }),
      ...(whole ? { cancelFreeBeforeMinutes: Number(form.minutes) } : {}),
    });
  }

  return (
    <AdminDataState loading={loading && !rules} error={loadError} onRetry={reload}>
      <Can permissionsState={effectivePermissions} permissions={MANAGE}>
        <button type="button" className="admin-secondary-button" data-testid="bar-deposit-rule-new" disabled={busy} onClick={() => { setError(""); setForm(BLANK); }}>＋ 设置定金规则</button>
      </Can>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="bar-deposit-rules-table">
          <thead><tr><th>适用范围</th><th>定金</th><th>免费取消时限</th><th>操作</th></tr></thead>
          <tbody>{rules?.length ? rules.map((rule) => (
            <tr key={rule.id} data-testid={`bar-deposit-rule-${rule.id}`}>
              <td>{scopeName(rule)}</td>
              <td>{stopped(rule) ? "已停用，客人不能自助订台" : rule.mode === "fixed" ? `固定 ${(rule.fixedAmountCent ?? 0) / 100} 元` : `最低消费的 ${(rule.ratioBps ?? 0) / 100}%`}</td>
              {/* 取消订台时后端只取全店规则的时限（BarEntryService.cancel）。 */}
              <td>{rule.scopeType === "bar" ? `预订时间前 ${rule.cancelFreeBeforeMinutes} 分钟` : "按全店规则"}</td>
              <td>{stopped(rule) ? "—" : (
                <Can permissionsState={effectivePermissions} permissions={MANAGE}>
                  {/* 定金算出 0 元即「暂未开放自助订台」；时限照带，已付定金的订台取消时仍按原时限退。 */}
                  <HighRiskConfirm label="停用" irreversible={false} disabled={busy} data-testid={`bar-deposit-rule-stop-${rule.id}`}
                    impact={rule.scopeType === "bar" ? "没有单独设规则的台型，客人不能再自助订台；员工代客订台不受影响。" : `${scopeName(rule)}客人不能再自助订台；员工代客订台不受影响。`}
                    onConfirm={() => void save({ scopeType: rule.scopeType, scopeId: rule.scopeId, mode: "fixed", fixedAmountCent: 0, cancelFreeBeforeMinutes: rule.cancelFreeBeforeMinutes })} />
                </Can>
              )}</td>
            </tr>
          )) : <tr><td colSpan={4} className="admin-muted-action">还没有定金规则，客人不能自助订台</td></tr>}</tbody>
        </table>
      </div>
      <FormModal open={form !== null} title="设置定金规则" testId="bar-deposit-rule-form" submitTestId="bar-deposit-rule-submit" submitLabel="保存" submitting={busy} error={error}
        description="台型单独设了规则的按台型，其余按全店；同一范围再设一次，新的顶替旧的。" onSubmit={submit} onClose={() => setForm(null)}
        validate={() => !(Number(form?.amount) > 0) ? "定金须大于 0；不开放自助订台请点「停用」。"
          : form?.scope === "bar" && !/^\d+$/.test(form.minutes.trim()) ? "请填写免费取消时限（分钟，整数）。" : null}>
        <label>适用范围<select data-testid="bar-deposit-rule-scope" value={form?.scope ?? ""} onChange={(event) => set({ scope: event.target.value })}>
          <option value="bar">全店</option>{Object.entries(TABLE_TYPES).map(([code, name]) => <option key={code} value={code}>{name}</option>)}</select></label>
        <label>计算方式<select data-testid="bar-deposit-rule-mode" value={form?.mode ?? ""} onChange={(event) => set({ mode: event.target.value })}>
          <option value="fixed">固定金额</option><option value="min_consumption_ratio">按最低消费的比例</option></select></label>
        <label>{form?.mode === "fixed" ? "定金（元）" : "占最低消费的百分比（%）"}<input data-testid="bar-deposit-rule-amount" type="number" min={0} step="0.01" value={form?.amount ?? ""}
          onChange={(event) => set({ amount: event.target.value })} /></label>
        {form?.scope === "bar" ? <label>免费取消时限（预订时间前多少分钟）<input data-testid="bar-deposit-rule-minutes" type="number" min={0} step={1} value={form.minutes}
          onChange={(event) => set({ minutes: event.target.value })} /></label> : null}
      </FormModal>
    </AdminDataState>
  );
}
