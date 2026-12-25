// 文件版本：V0.01
import React from "react";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { loadSecondary, type SecondaryResource } from "../hooks/useAdminResource";
import type { AdminPageProps, BarBillRow } from "../types";

// 第 1122 条 1122-R5（BSM:1070「现场打折，由店长、主理人、营销负责人、夜班值班经理、娱乐平台公司负责人、项目负责人及更高层级当场给予」
// 「现场打折按整单执行」「现场打折必须选择原因分类」）：收银处给所选账单打折、改折、撤销。
// 能不能打看后端认不认岗位，不看权限码（店长、主理人、夜班值班经理、娱乐平台公司负责人没有专门的码）。

type Options = { allowed: false } | {
  allowed: true; lowestRatioBps: number; goodsAmountCent: number; onSiteDiscountCent: number; retainedDiscountCent: number;
  remainingDiscountCent: number; reasonCategories: string[]; lockedReason?: string | null;
};

const NONE: Options = { allowed: false };
const FULL_PRICE_BPS = 10_000;
const yuan = (cent: number) => `¥${(cent / 100).toFixed(2)}`;

export function BarOnSiteDiscountSection({ api, bill, busy, onInvalid, onSubmit }: {
  api: AdminPageProps["api"]; bill: BarBillRow; busy: boolean;
  onInvalid: (message: string) => boolean;
  onSubmit: (body: { payableRatioBps: number; reasonCategory?: string; reason?: string }, done: () => void) => void;
}) {
  const [{ data: options, notice }, setLoaded] = React.useState<SecondaryResource<Options>>({ data: NONE, notice: null });
  const [folds, setFolds] = React.useState("");
  const [category, setCategory] = React.useState("");
  const [reason, setReason] = React.useState("");

  // 账单每次刷新都是新对象，跟着重读还能减多少。
  React.useEffect(() => {
    let alive = true;
    void loadSecondary(() => api.get<Options>(`/api/v1/bar/bills/${encodeURIComponent(bill.id ?? "")}/discount-options`), NONE)
      .then((loaded) => { if (alive) setLoaded(loaded); });
    return () => { alive = false; };
  }, [api, bill]);

  if (notice) return <p data-testid="bar-bill-discount-unavailable">现场打折：{notice}</p>;
  if (!options.allowed) return null;
  if (options.lockedReason) return <p data-testid="bar-bill-discount-locked">现场打折：{options.lockedReason}</p>;

  const { goodsAmountCent: goods, onSiteDiscountCent: given, retainedDiscountCent: retained, lowestRatioBps: lowest } = options;
  const ratio = /^\d+(\.\d{1,3})?$/.test(folds.trim()) ? Math.round(Number(folds) * 1000) : 0;

  function validate() {
    onInvalid("");
    if (ratio < lowest || ratio >= FULL_PRICE_BPS) return onInvalid(`打几折填 10 以下的数，如 8.5 就是八五折；您最低只能打 ${lowest / 1000} 折。`);
    return category ? true : onInvalid("请选择打折原因。");
  }

  function submit(payableRatioBps: number, reasonCategory?: string) {
    onSubmit({ payableRatioBps, reasonCategory, reason: reason.trim() || undefined }, () => { setFolds(""); setCategory(""); setReason(""); });
  }

  return (
    <div className="admin-form-row" data-testid="bar-bill-discount-form">
      <span data-testid="bar-bill-discount-room">
        {`折前商品 ${yuan(goods)}，已打折减 ${yuan(given)}，您最低可打 ${lowest / 1000} 折，最多还能减 ${yuan(options.remainingDiscountCent)}`
          + (retained > 0 ? `（留款在别的账单上打过折的 ${yuan(retained)} 已算在内）` : "")}
      </span>
      <label>打几折<input aria-label="打几折" inputMode="decimal" value={folds} onChange={(e) => setFolds(e.target.value)} placeholder="八五折填 8.5" /></label>
      <label>打折原因<select aria-label="打折原因" value={category} onChange={(e) => setCategory(e.target.value)}>
        <option value="">请选择</option>
        {options.reasonCategories.map((one) => <option key={one} value={one}>{one}</option>)}
      </select></label>
      <label>打折说明（选填）<input aria-label="打折说明" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <HighRiskConfirm
        label="现场打折"
        impact={`整张账单打 ${ratio / 1000} 折，一共减 ${yuan(Math.max(0, goods - Math.round((goods * ratio) / FULL_PRICE_BPS) - retained))}，以前打过的以这次为准。收过款后不能再改，要改须先结清、反结。`}
        irreversible={false}
        disabled={busy}
        precheck={validate}
        onConfirm={() => submit(ratio, category)}
        data-testid="bar-bill-discount-submit"
      />
      {given > 0 ? (
        <HighRiskConfirm
          label="撤销打折"
          impact={`取消现场打折，应付加回 ${yuan(given)}。`}
          irreversible={false}
          disabled={busy}
          onConfirm={() => submit(FULL_PRICE_BPS)}
          data-testid="bar-bill-discount-undo"
        />
      ) : null}
    </div>
  );
}
