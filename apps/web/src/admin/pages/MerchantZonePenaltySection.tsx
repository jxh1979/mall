// 文件版本：V0.01
import React from "react";
import { cnDate } from "../components/RowDetailDrawer";
import type { AdminPageProps } from "../types";

// 第 661 条（看-33「商户可以看到处罚记录和扣分记录」；PGM:659 各经营项目的一起列；BSM:1324 异议与投诉同一通道）：本店处罚与扣分，只读。
type Penalty = { id: string; projectName: string; penaltyPoints: number; reason: string; recordedAt: string };

export function MerchantZonePenaltySection({ api }: Pick<AdminPageProps, "api">) {
  const [rows, setRows] = React.useState<Penalty[]>([]);
  const [error, setError] = React.useState("");
  React.useEffect(() => {
    api.get<Penalty[]>("/api/v1/merchant-portal/penalties")
      .then((data) => setRows(Array.isArray(data) ? data : []))
      .catch((e) => setError(e instanceof Error ? e.message : "处罚记录读取失败"));
  }, [api]);
  return (
    <div data-testid="merchant-zone-penalties">
      <h3>处罚与扣分记录</h3>
      {error ? <div className="admin-form-error">{error}</div> : rows.length === 0 ? <p className="admin-muted-action">暂无处罚记录。</p> : (
        <div className="admin-table-scroll">
          <table className="admin-table">
            <thead><tr><th>项目</th><th>时间</th><th>扣分</th><th>原因</th></tr></thead>
            <tbody>{rows.map((row) => (
              <tr key={row.id}>
                <td>{row.projectName}</td>
                <td>{cnDate(row.recordedAt)}</td>
                <td className="admin-num">{row.penaltyPoints}</td>
                <td style={{ whiteSpace: "pre-line" }}>{row.reason}</td>
              </tr>
            ))}</tbody>
          </table>
        </div>
      )}
      <p className="admin-muted-action">对处罚有异议的，在「我的工单」里提投诉，由客户关怀部受理。</p>
    </div>
  );
}
