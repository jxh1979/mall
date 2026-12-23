// 文件版本：V0.01
import React from "react";
import { ApiError } from "../../shared/apiError";
import type { AdminApiClient, BarComboRow, BarProductRow } from "../types";

export type FirstOrder = { items: Array<{ productId?: string; comboId?: string; quantity: number }>; amountCent: number };
type Goods = { key: string; name: string; priceCent: number; item: { productId: string } | { comboId: string } };

const yuan = (cent: number) => `${(cent / 100).toFixed(2)} 元`;

/**
 * 第十八批 EI 段 739-R4（BSM:1065「有最低消费的台位，所选可计入最低消费的商品金额达到该台位适用的最低消费，才能确认开台并提交首单」）：
 * 开台表单里给选定台位选首单——列本酒吧在售的商品与启用中的套餐，按数量算已选金额，写明本台最低消费与还差多少；金额以后端成单为准。
 */
export function BarOpenFirstOrder({ api, barId, minConsumptionCent, onChange }: {
  api: AdminApiClient;
  barId: string;
  minConsumptionCent: number;
  onChange: (order: FirstOrder) => void;
}) {
  const [goods, setGoods] = React.useState<Goods[]>([]);
  const [notices, setNotices] = React.useState<string[]>([]);
  const [quantities, setQuantities] = React.useState<Record<string, string>>({});

  React.useEffect(() => {
    let cancelled = false;
    const failed: string[] = [];
    function load<T>(path: string, denied: string, broken: string) {
      return api.get<T[]>(path).catch((error: unknown) => {
        failed.push(error instanceof ApiError && error.detail.status === 403 ? denied : broken);
        return [] as T[];
      });
    }
    void Promise.all([
      load<BarProductRow>("/api/v1/bar/products", "没有查看酒吧商品的权限，不能选首单", "酒吧商品读取失败，请重新选台位再试"),
      load<BarComboRow>(`/api/v1/bar/catalog/combos?bar_id=${encodeURIComponent(barId)}`, "没有查看酒吧套餐的权限，首单不能选套餐", "酒吧套餐读取失败，请重新选台位再试"),
    ]).then(([products, combos]) => {
      if (cancelled) return;
      setNotices(failed);
      setGoods([
        ...products.filter((row) => row.barId === barId && !row.soldOut && !row.archivedAt && (row.deleteStatus ?? "none") === "none")
          .map((row) => ({ key: `product-${row.id}`, name: row.productName ?? row.id, priceCent: row.priceCent ?? 0, item: { productId: row.id } })),
        ...combos.filter((row) => row.status === "active")
          .map((row) => ({ key: `combo-${row.id}`, name: `套餐 ${row.comboName ?? row.id}`, priceCent: row.priceCent ?? 0, item: { comboId: row.id } })),
      ]);
    });
    return () => { cancelled = true; };
  }, [api, barId]);

  function pick(next: Record<string, string>): FirstOrder {
    const picked = goods.map((row) => ({ ...row, quantity: Number(next[row.key] ?? 0) })).filter((row) => Number.isInteger(row.quantity) && row.quantity > 0);
    return {
      items: picked.map((row) => ({ ...row.item, quantity: row.quantity })),
      amountCent: picked.reduce((sum, row) => sum + row.priceCent * row.quantity, 0),
    };
  }

  function change(key: string, value: string) {
    const next = { ...quantities, [key]: value };
    setQuantities(next);
    onChange(pick(next));
  }

  const { amountCent } = pick(quantities);
  const gapCent = minConsumptionCent - amountCent;
  return (
    <div data-testid="bar-first-order">
      <p data-testid="bar-first-order-summary">
        首单：已选 {yuan(amountCent)}{minConsumptionCent > 0 ? `，本台最低消费 ${yuan(minConsumptionCent)}` : "（本台没有最低消费，可不选）"}{gapCent > 0 ? `，还差 ${yuan(gapCent)}，选够才能开台` : ""}
      </p>
      {notices.length > 0 ? <p className="admin-inline-error" data-testid="bar-first-order-notice">{notices.join("；")}</p> : null}
      <div className="admin-form-row" style={{ maxHeight: 240, overflowY: "auto" }}>
        {goods.map((row) => (
          <label key={row.key}>{row.name}（{yuan(row.priceCent)}）
            <input data-testid={`bar-first-order-${row.key}`} type="number" min={0} step={1} value={quantities[row.key] ?? ""} onChange={(event) => change(row.key, event.target.value)} placeholder="数量" />
          </label>
        ))}
      </div>
    </div>
  );
}
