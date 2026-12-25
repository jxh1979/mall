// 文件版本：V0.03
import React from "react";
import { FormModal } from "../components/FormModal";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { cnDate } from "../components/RowDetailDrawer";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps } from "../types";

// 本人办理的一笔柜台开卡充值（后端 listMyStoredValueCounterTopups，unwrap 已 camel 化）；手机号只给掩码。
type MineRow = {
  txnId: string;
  accountId: string;
  customerId: string;
  cardScope: string;
  projectId: string | null;
  projectName: string | null;
  merchantId: string | null;
  maskedPhone: string | null;
  principalCent: number;
  bonusCent: number;
  paymentMethod: string;
  posTransactionNo: string | null;
  createdAt: string;
  reversible: boolean;
  counterTopupBlockedReason?: string | null;
  reversalRequestId: string | null;
  reversalRequestStatus: string | null;
  rejectComment: string | null;
};

const BASE = "/api/v1/loyalty/stored-value";
const TOPUP = ["customer.stored_value.topup"];
const PAYMENT_LABELS: Record<string, string> = { cash: "现金", pos: "POS 刷卡" };
const STATUS_LABELS: Record<string, string> = { pending_approval: "待审批", approved: "已撤销或已更正", rejected: "已驳回", withdrawn: "已撤回" };
const USED = "这笔钱已经用掉，只能走退卡";
const yuan = (cent: number) => (cent / 100).toFixed(2);
const errorText = (error: unknown, fallback: string) => (error instanceof Error ? error.message : fallback);

function statusText(row: MineRow) {
  if (!row.reversalRequestStatus) return "—";
  const label = STATUS_LABELS[row.reversalRequestStatus] ?? row.reversalRequestStatus;
  return row.reversalRequestStatus === "rejected" && row.rejectComment ? `${label}，驳回意见：${row.rejectComment}` : label;
}

/**
 * 「我最近办理的柜台充值」（储值开卡与退卡页 ADM-CUS-006 开卡区下方）。第十八批 CT 段第 424 条（第十八批裁决 105 A4，操作员选「主管批准撤销该笔」：
 * 「办理人填理由、本店主管（直接上级）批准后撤销该笔：本金与赠送金一并扣回，钱当面退还，留痕；这笔钱已经用掉的不能撤，只能走退卡。」）：列本人作为收款人
 * 办理的最近 50 笔，录错的填理由申请撤销（直接上级在主管复核页批准或驳回；最高权限本人提交当场撤销）；这笔钱已用掉的按钮变灰并写明只能走退卡（规矩 36）；
 * 待审批的本人可撤回（规矩 48）。页上有客人掩码手机号，属敏感页（PGM:687），载入后登记看到的卡。
 */
export function StoredValueCounterTopupReversalList({ api, effectivePermissions, setActionResult, setGlobalError, reportViewedObjects, reloadKey }:
  Pick<AdminPageProps, "api" | "effectivePermissions" | "setActionResult" | "setGlobalError" | "reportViewedObjects"> & { reloadKey: number }) {
  const [rows, setRows] = React.useState<MineRow[]>([]);
  const [target, setTarget] = React.useState<MineRow | null>(null);
  const [reason, setReason] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [outcome, setOutcome] = React.useState("");

  async function load() {
    try {
      // unwrap 已取出 data.items；对非数组返回容错。
      const data = await api.get<MineRow[]>(`${BASE}/counter-topups/mine`);
      setRows(Array.isArray(data) ? data : []);
    } catch (error) {
      setGlobalError(errorText(error, "本人办理的柜台充值读取失败"));
    }
  }

  // eslint-disable-next-line react-hooks/exhaustive-deps -- 开卡充值成功后由 reloadKey 触发重读
  React.useEffect(() => { void load(); }, [api, reloadKey]);
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => reportViewedObjects?.("customer_stored_value",
    rows.map((row) => ({ id: row.accountId, customerId: row.customerId, merchantId: row.merchantId }))), [rows, reportViewedObjects]);

  async function requestReversal() {
    if (!target) return;
    setBusy(true);
    try {
      const result = await api.post<{ status?: string }>(`${BASE}/counter-topups/${encodeURIComponent(target.txnId)}/reversal-requests`,
        { reason: reason.trim() });
      setActionResult(result);
      setOutcome(result?.status === "approved" ? "已撤销" : "已提交，待直接上级审批");
      setTarget(null);
      setReason("");
      await load();
    } catch (error) {
      setGlobalError(errorText(error, "申请撤销失败"));
    } finally {
      setBusy(false);
    }
  }

  async function withdraw(requestId: string) {
    try {
      const result = await api.post<unknown>(`${BASE}/counter-topup-reversal-requests/${encodeURIComponent(requestId)}/withdraw`, {});
      setActionResult(result);
      setOutcome("已撤回撤销申请");
      await load();
    } catch (error) {
      setGlobalError(errorText(error, "撤回撤销申请失败"));
    }
  }

  function action(row: MineRow) {
    if (row.reversalRequestStatus === "approved") return "—";
    if (row.reversalRequestStatus === "pending_approval" && row.reversalRequestId) {
      const requestId = row.reversalRequestId;
      return (
        <HighRiskConfirm label="撤回申请" impact="撤回后该笔撤销申请作废，直接上级那边的待审单一并撤掉，之后可重新申请" irreversible={false}
          onConfirm={() => void withdraw(requestId)} permissionsState={effectivePermissions} permissions={TOPUP}
          data-testid={`stored-value-counter-topup-withdraw-${row.txnId}`} />
      );
    }
    return (
      <>
        <PermissionButton permissionsState={effectivePermissions} permissions={TOPUP} disabled={!row.reversible} disabledHint={row.counterTopupBlockedReason ?? USED}
          data-testid={`stored-value-counter-topup-reverse-${row.txnId}`} onClick={() => { setReason(""); setTarget(row); }}>申请撤销</PermissionButton>
        {!row.reversible && <span>{row.counterTopupBlockedReason ?? USED}</span>}
      </>
    );
  }

  return (
    <div data-testid="stored-value-counter-topup-reversals">
      <h4>我最近办理的柜台充值</h4>
      {outcome && <p data-testid="stored-value-counter-topup-reversal-outcome">{outcome}</p>}
      {rows.length === 0 ? <p>暂无本人办理的柜台充值。</p> : (
        <div className="admin-table-scroll">
          <table className="admin-table">
            <thead>
              <tr><th>时间</th><th>客人手机号</th><th>卡</th><th>本金（元）</th><th>赠送金（元）</th><th>收款方式</th><th>POS 流水号</th>
                <th>撤销申请状态</th><th>操作</th></tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.txnId} data-testid={`stored-value-counter-topup-row-${row.txnId}`}>
                  <td>{cnDate(row.createdAt)}</td>
                  <td>{row.maskedPhone ?? "—"}</td>
                  <td>{row.cardScope === "merchant" ? "商户卡" : `综合体通用卡（${row.projectName ?? row.projectId ?? ""}）`}</td>
                  <td>{yuan(row.principalCent)}</td>
                  <td>{yuan(row.bonusCent)}</td>
                  <td>{PAYMENT_LABELS[row.paymentMethod] ?? row.paymentMethod}</td>
                  <td>{row.posTransactionNo ?? "—"}</td>
                  <td>{statusText(row)}</td>
                  <td>{action(row)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <FormModal
        open={target !== null}
        title="申请撤销柜台充值"
        description="直接上级批准后撤销该笔：本金与赠送金一并扣回，钱由柜台当面退还客人。"
        testId="stored-value-counter-topup-reversal-form"
        submitTestId="stored-value-counter-topup-reversal-submit"
        submitLabel="提交撤销申请"
        submitting={busy}
        validate={() => (reason.trim() ? null : "请填写撤销理由")}
        onSubmit={() => void requestReversal()}
        onClose={() => setTarget(null)}
      >
        {target && <p>{target.maskedPhone ?? "—"}，本金 {yuan(target.principalCent)} 元、赠送金 {yuan(target.bonusCent)} 元</p>}
        <label>撤销理由<input aria-label="撤销理由" maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      </FormModal>
    </div>
  );
}
