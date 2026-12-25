// 文件版本：V0.01
import React from "react";
import { cnDate } from "../components/RowDetailDrawer";
import { shortId } from "../format/ids";
import type { AdminPageProps } from "../types";

// 1119-R4（BSM:1348「折算结果超过约定月数的一律清退」「清退按提前终止办理」；BSM:1353 退租日由人填、走多级审批）：到线的商户与办提前终止的入口，每次打开现算。
type EvictionRow = {
  projectId: string; projectName: string; merchantId: string; merchantName: string; contractIds: string[];
  arrearsCent: number; depositCent: number; monthlyCent: number; reason: string; oldestDueDate: string;
};

const yuan = (cent: number) =>
  `${new Intl.NumberFormat("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(cent / 100)} 元`;

/** refreshKey 变了就重新读取；onTerminate 把合同和原因带进下面的变更表单。 */
export function ContractEvictionSection({ api, refreshKey, onTerminate }: Pick<AdminPageProps, "api"> & {
  refreshKey: number; onTerminate: (contractId: string, reason: string) => void;
}) {
  const [rows, setRows] = React.useState<EvictionRow[] | null>(null);
  const [error, setError] = React.useState("");
  React.useEffect(() => {
    api.get<EvictionRow[]>("/api/v1/contracts/eviction-line")
      .then((data) => { setRows(Array.isArray(data) ? data : []); setError(""); })
      .catch((e) => setError(e instanceof Error ? e.message : "名单读取失败"));
  }, [api, refreshKey]);
  return (
    <div data-testid="contract-eviction-section">
      <h3>到清退线的商户</h3>
      {error ? <div className="admin-form-error">{error}</div>
        : rows === null ? <p className="admin-muted-action">加载中...</p>
        : rows.length === 0 ? <p className="admin-muted-action">目前没有商户到清退线</p> : (
          <div className="admin-table-scroll">
            <table className="admin-table">
              <thead><tr><th>综合体</th><th>商户</th><th>逾期欠费</th><th>押金</th><th>一个月应缴</th><th>原因</th><th>最早到期日</th><th className="admin-op-col">操作</th></tr></thead>
              <tbody>{rows.map((row) => (
                <tr key={`${row.projectId}|${row.merchantId}`} data-testid={`contract-eviction-${row.merchantId}`}>
                  <td>{row.projectName}</td>
                  <td>{row.merchantName}</td>
                  <td className="admin-num">{yuan(row.arrearsCent)}</td>
                  <td className="admin-num">{yuan(row.depositCent)}</td>
                  <td className="admin-num">{yuan(row.monthlyCent)}</td>
                  <td>{row.reason}</td>
                  <td>{cnDate(row.oldestDueDate)}</td>
                  <td className="admin-op-col">{row.contractIds.map((id) => (
                    <button key={id} type="button" title={id} data-testid={`contract-eviction-terminate-${id}`} onClick={() => onTerminate(id, row.reason)}>
                      办提前终止{row.contractIds.length > 1 ? `（合同 ${shortId(id)}）` : ""}
                    </button>
                  ))}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        )}
    </div>
  );
}
