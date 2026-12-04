// 文件版本：V0.01
import React from "react";
import type { AdminPageProps } from "../../types";
import { cnDate } from "../../components/RowDetailDrawer";
import { TablePager } from "../../components/TablePager";
import { retroYuan } from "../../i18n/retroLabels";
import { RETRO_BASE } from "./RetroApplicationSummary";

// 第十八批 DH 段第 395 条 SVC-R9（追-125「申请页按月一行，点开能看每张票」）：门票综合服务费追溯某计费月的每张票（settlementConfigListRetroServiceFeeTickets），
// 分页；该月有封顶时写一句以月合计为准；金额「¥」两位小数，全中文、不露编号。
type Ticket = {
  ticketNo: string; soldOn: string; baseCent: number; originalLabel: string; originalFeeCent: number; retroFeeCent: number;
  locksMonthCap: boolean; refunded: boolean;
};
const SIZE = 50;

type Props = Pick<AdminPageProps, "api"> & { applicationId: string; monthId: string; title: string; capped: boolean; onClose: () => void };

export function RetroServiceFeeTickets({ api, applicationId, monthId, title, capped, onClose }: Props) {
  const [page, setPage] = React.useState(1);
  const [data, setData] = React.useState<{ items: Ticket[]; total: number }>({ items: [], total: 0 });
  const [error, setError] = React.useState("");
  React.useEffect(() => {
    let alive = true;
    api.getPaged<Ticket>(`${RETRO_BASE}/${encodeURIComponent(applicationId)}/service-fee-months/${encodeURIComponent(monthId)}/tickets?page=${page}&size=${SIZE}`)
      .then((r) => { if (alive) setData({ items: r.items ?? [], total: r.total ?? 0 }); })
      .catch((e: unknown) => { if (alive) setError(e instanceof Error ? e.message : "每张票读取失败"); });
    return () => { alive = false; };
  }, [api, applicationId, monthId, page]);
  const pageCount = Math.max(1, Math.ceil(data.total / SIZE));
  return (
    <div className="admin-table-scroll" data-testid="retro-service-fee-tickets">
      <div className="admin-section-title">{title} 每张票<button type="button" onClick={onClose}>收起</button></div>
      {capped ? <p className="admin-muted-action" data-testid="retro-service-fee-cap-note">月合计按封顶后计算，与逐张之和不一致时以月合计为准。</p> : null}
      {error ? <p className="admin-error">{error}</p> : null}
      <table className="admin-table">
        <thead><tr><th>票号</th><th>卖出日</th><th>实付</th><th>原来那版</th><th>原服务费</th><th>重算服务费</th><th>备注</th></tr></thead>
        <tbody>{data.items.map((t) => (
          <tr key={t.ticketNo}>
            <td>{t.ticketNo}</td><td>{cnDate(t.soldOn)}</td><td>{retroYuan(t.baseCent)}</td><td>{t.originalLabel}</td>
            <td>{retroYuan(t.originalFeeCent)}</td><td>{retroYuan(t.retroFeeCent)}</td>
            <td>{[t.locksMonthCap ? "该月第一张（月封顶跟它走）" : "", t.refunded ? "已退票" : ""].filter(Boolean).join("；") || "—"}</td>
          </tr>
        ))}</tbody>
      </table>
      <TablePager testid="retro-service-fee-tickets-pager" page={page} pageCount={pageCount} total={data.total}
        onPrev={() => setPage((p) => Math.max(1, p - 1))} onNext={() => setPage((p) => Math.min(pageCount, p + 1))} />
    </div>
  );
}
