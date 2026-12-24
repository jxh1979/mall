// 文件版本：V0.01
import React from "react";
import { FormModal } from "./FormModal";

/** 第 1120 条（ENUM:257、BSM:1348「第三方收银未按约定回流的……」）：餐饮、零售店按抽成收租的合同，出账前先说明这个月的收银数据有没有按约定回传。 */
export function PeriodBillsModal({ period, onSubmit, onClose }: {
  period: string;
  /** 按约定回传的不带理由。失败抛错，原文留在弹窗里。 */
  onSubmit: (reflowMissingReason?: string) => Promise<void>;
  onClose: () => void;
}) {
  const [reflow, setReflow] = React.useState("");
  const [reason, setReason] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  const [error, setError] = React.useState("");
  const missing = reflow === "missing";
  async function submit() {
    setSubmitting(true);
    setError("");
    try {
      await onSubmit(missing ? reason.trim() : undefined);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
      setSubmitting(false);
    }
  }
  return (
    <FormModal open title={`${period} 排租金应收`} testId="contract-period-bills-modal" submitTestId="contract-period-bills-submit" submitLabel="出账"
      submitting={submitting} error={error} onSubmit={() => void submit()} onClose={onClose}
      validate={() => !reflow ? "请选择本月收银数据有没有按约定回传" : missing && !reason.trim() ? "请填写没按约定回传的理由" : null}>
      <label>本月收银数据<select aria-label="本月收银数据" value={reflow} onChange={(e) => setReflow(e.target.value)}>
        <option value="">请选择</option>
        <option value="returned">已按约定回传</option>
        <option value="missing">没按约定回传</option>
      </select></label>
      {missing ? (<>
        <label>没按约定回传的理由<input aria-label="没按约定回传的理由" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        <p className="admin-muted-action">本月租金不按营业额算，取两个数里高的：保底额的两倍；保底额加参照期内最高一个月的抽成额。出账后补传也不再改。</p>
      </>) : null}
    </FormModal>
  );
}
