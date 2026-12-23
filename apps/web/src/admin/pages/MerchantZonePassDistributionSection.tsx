// 文件版本：V0.01
import React from "react";
import { TablePager } from "../components/TablePager";
import type { AdminPageProps } from "../types";
import { yuan } from "./retro/PoolOverflowApply";

// 第 660 条（ENUM:52「通票分账的计算规则对该酒吧主理人完全可见，包括本店当期核销入场人数、本店在第二段的排名与流量名次、本店适用的第一段固定额或单价、
// 以及每一张票本店能分到多少；仅其他酒吧分得的具体金额不对其开放」；BSM:1796「主理人侧只看不改」）：本店通票逐票分账明细，只读。
type Share = {
  ticketNo: string; ticketName: string; personNo: number; visitNo: number; segment: number; amountCent: number; status: string;
  // 第一段只有前两项，第二段只有后四项；暂挂的没排名，名次与比例为空；第二段只有两家的，比例与余额为空。
  ruleType?: string | null; ruleAmountCent?: number | null;
  participantCount?: number | null; rankNo?: number | null; sharePct?: number | null; segmentPoolCent?: number | null;
};
// 没有可看的单时只有 bills 是空数组，其余都是空值。
type Distribution = {
  bills: Array<{ billId: string; month: string; projectName?: string | null }>;
  billId: string; guestCount: number; flowRank?: number | null; totalAmountCent: number;
  items: { items: Share[]; page: number; pageSize: number; total: number };
};

const STATUS_LABELS: Record<string, string> = {
  settled: "已核销分得", unverified: "未核销不分", suspended: "当月暂挂，补配后在以后的单里续算", resumed: "补配后续算",
};

function shareText(row: Share): string {
  if (row.segment === 1) return `第一段，${row.ruleType === "per_guest" ? "每人" : "固定"} ${yuan(row.ruleAmountCent ?? 0)}`;
  const rank = row.rankNo ? `${row.participantCount} 家里排第 ${row.rankNo}` : `${row.participantCount} 家参与，当月没排名`;
  const share = row.sharePct == null ? "" : `，占 ${row.sharePct}%`;
  return `第二段，${rank}${share}${row.segmentPoolCent == null ? "" : `，第二段余额 ${yuan(row.segmentPoolCent)}`}`;
}

export function MerchantZonePassDistributionSection({ api }: Pick<AdminPageProps, "api">) {
  const [query, setQuery] = React.useState({ billId: "", page: 1 });
  const [data, setData] = React.useState<Distribution | null>(null);
  const [error, setError] = React.useState("");
  React.useEffect(() => {
    let stale = false;
    setError("");
    api.get<Distribution>(`/api/v1/merchant-portal/pass-distributions?page=${query.page}${query.billId ? `&bill_id=${encodeURIComponent(query.billId)}` : ""}`)
      .then((next) => { if (!stale) setData(next); })
      .catch((e) => { if (!stale) setError(e instanceof Error ? e.message : "通票分账明细读取失败"); });
    return () => { stale = true; };
  }, [api, query]);
  const bills = data?.bills ?? [];
  if (!error && bills.length === 0) return null;
  const manyProjects = new Set(bills.flatMap((bill) => bill.projectName ?? [])).size > 1;
  return (
    <div data-testid="merchant-zone-pass-distribution">
      <h3>通票分账明细</h3>
      {data && bills.length > 0 ? (
        <label>单据{" "}
          <select data-testid="merchant-zone-pass-bill" value={query.billId || data.billId} onChange={(e) => setQuery({ billId: e.target.value, page: 1 })}>
            {bills.map((bill) => {
              const [year, month] = bill.month.split("-");
              return <option key={bill.billId} value={bill.billId}>{`${year} 年 ${Number(month)} 月${manyProjects && bill.projectName ? ` ${bill.projectName}` : ""}`}</option>;
            })}
          </select>
        </label>
      ) : null}
      {error ? <div className="admin-form-error">{error}</div> : data ? (
        <>
          <div className="admin-kpi-grid">
            <div className="admin-kpi-card"><span>核销入场人数</span><strong data-testid="merchant-zone-pass-guest-count">{data.guestCount}</strong><small>本店当月</small></div>
            <div className="admin-kpi-card"><span>流量名次</span><strong data-testid="merchant-zone-pass-flow-rank">{data.flowRank ? `第 ${data.flowRank} 名` : "未编"}</strong><small>按当月各店核销入场人数排</small></div>
            <div className="admin-kpi-card"><span>本店分得合计</span><strong data-testid="merchant-zone-pass-total">{yuan(data.totalAmountCent)}</strong><small>未核销与暂挂的不计</small></div>
          </div>
          <div className="admin-table-scroll">
            <table className="admin-table">
              <thead><tr><th>票号</th><th>票种</th><th>第几人份</th><th>第几次入场</th><th>怎么分</th><th>本店分得</th><th>状态</th></tr></thead>
              <tbody>{data.items.items.map((row) => (
                <tr key={`${row.ticketNo}-${row.personNo}-${row.visitNo}`} data-testid={`merchant-zone-pass-row-${row.ticketNo}-${row.personNo}-${row.visitNo}`}>
                  <td>{row.ticketNo}</td>
                  <td>{row.ticketName}</td>
                  <td>{row.personNo}</td>
                  <td>{row.visitNo}</td>
                  <td>{shareText(row)}</td>
                  <td className="admin-num">{yuan(row.amountCent)}</td>
                  <td>{STATUS_LABELS[row.status] ?? "未知状态"}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
          <TablePager testid="merchant-zone-pass-pager" page={data.items.page} pageCount={Math.ceil(data.items.total / data.items.pageSize)} total={data.items.total}
            onPrev={() => setQuery({ billId: data.billId, page: data.items.page - 1 })} onNext={() => setQuery({ billId: data.billId, page: data.items.page + 1 })} />
        </>
      ) : null}
    </div>
  );
}
