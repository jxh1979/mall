// 文件版本：V0.01
import React from "react";
import { FormModal } from "../components/FormModal";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { cnDate } from "../components/RowDetailDrawer";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps } from "../types";

// 当前账号可以发起更正的一笔柜台充值（后端 listStoredValueCounterTopupCorrectionCandidates，unwrap 已 camel 化）；手机号只给掩码。
type CandidateRow = {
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
  cashierName: string;
  correctable: boolean;
  correctBlockedReason: string | null;
  reversalRequestId: string | null;
  reversalRequestStatus: string | null;
  rejectComment: string | null;
  mine: boolean;
};

const BASE = "/api/v1/loyalty/stored-value";
const TOPUP = ["customer.stored_value.topup"];
const PAYMENT_LABELS: Record<string, string> = { cash: "现金", pos: "POS 刷卡" };
const STATUS_LABELS: Record<string, string> = { pending_approval: "待审批", approved: "已撤销或已更正", rejected: "已驳回", withdrawn: "已撤回" };
const IMPACT = "不退钱，这笔本金和赠送金会从原号码转到新号码";
const yuan = (cent: number) => (cent / 100).toFixed(2);
const errorText = (error: unknown, fallback: string) => (error instanceof Error ? error.message : fallback);

function statusText(row: CandidateRow) {
  if (!row.reversalRequestStatus) return "—";
  const label = STATUS_LABELS[row.reversalRequestStatus] ?? row.reversalRequestStatus;
  return row.reversalRequestStatus === "rejected" && row.rejectComment ? `${label}，驳回意见：${row.rejectComment}` : label;
}

/**
 * 「下属办错手机号的充值更正」（储值开卡与退卡页 ADM-CUS-006 开卡区下方）。第 1184 条（BSM:833「录错手机号、该笔充值从未使用，而原办理人已离职、停岗等
 * 无法办理的，由原办理人的直接上级凭原收款凭据发起，经再上一级批准、财务复核后，把该笔充值的本金与赠送金改到正确的充值人名下，不退钱」）：没有这样的充值时
 * 整块不显示；用过的、已有申请的写明原因（规矩 36）；待审批的本人可撤回（规矩 48）；最高权限本人提交当场更正。页上有客人掩码手机号，载入后登记看到的卡（PGM:687）。
 */
export function StoredValueCounterTopupCorrectionList({ api, effectivePermissions, setActionResult, setGlobalError, reportViewedObjects, reloadKey, master }:
  Pick<AdminPageProps, "api" | "effectivePermissions" | "setActionResult" | "setGlobalError" | "reportViewedObjects"> & { reloadKey: number; master: boolean }) {
  const [rows, setRows] = React.useState<CandidateRow[]>([]);
  const [from, setFrom] = React.useState("");
  const [to, setTo] = React.useState("");
  const [target, setTarget] = React.useState<CandidateRow | null>(null);
  const [phone, setPhone] = React.useState("");
  const [reason, setReason] = React.useState("");
  const [proofs, setProofs] = React.useState<{ id: string; name: string }[]>([]);
  const [financeReviewer, setFinanceReviewer] = React.useState("");
  const [uploading, setUploading] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const [formError, setFormError] = React.useState("");
  const [outcome, setOutcome] = React.useState("");
  const [version, setVersion] = React.useState(0);

  React.useEffect(() => {
    let stale = false;
    const query = new URLSearchParams({ ...(from ? { from } : {}), ...(to ? { to } : {}) }).toString();
    // unwrap 已取出 data.items；对非数组返回容错。
    api.get<CandidateRow[]>(`${BASE}/counter-topup-corrections/candidates${query ? `?${query}` : ""}`)
      .then((data) => { if (!stale) setRows(Array.isArray(data) ? data : []); })
      .catch((error) => { if (!stale) setGlobalError(errorText(error, "可更正的柜台充值读取失败")); });
    return () => { stale = true; };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- 开卡充值成功由 reloadKey、本块办理后由 version 触发重读
  }, [api, from, to, reloadKey, version]);
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => reportViewedObjects?.("customer_stored_value",
    rows.map((row) => ({ id: row.accountId, customerId: row.customerId, merchantId: row.merchantId }))), [rows, reportViewedObjects]);

  function choose(row: CandidateRow) {
    setPhone("");
    setReason("");
    setProofs([]);
    setFinanceReviewer("");
    setFormError("");
    setTarget(row);
  }

  async function upload(files: FileList | null) {
    if (!files?.length || !api.postForm) return;
    setUploading(true);
    setFormError("");
    try {
      for (const file of Array.from(files)) {
        const form = new FormData();
        form.append("file", file);
        form.append("business_type", "stored_value_counter_topup_correction");
        const saved = await api.postForm<{ id: string }>("/api/v1/evidence/attachments/upload", form);
        setProofs((current) => [...current, { id: saved.id, name: file.name }]);
      }
    } catch (error) {
      setFormError(errorText(error, "凭据上传失败"));
    } finally {
      setUploading(false);
    }
  }

  function validate() {
    if (!phone.trim()) return "请填写正确手机号";
    if (!reason.trim()) return "请填写更正理由";
    if (proofs.length === 0) return "请上传原收款凭据图片";
    return !master && !financeReviewer.trim() ? "请填写财务复核人账号" : null;
  }

  async function requestCorrection() {
    if (!target || !window.confirm(`确认执行高危操作：${master ? "更正" : "提交更正申请"}？\n影响：${IMPACT}`)) return;
    setBusy(true);
    setFormError("");
    try {
      const result = await api.post<{ status?: string }>(`${BASE}/counter-topups/${encodeURIComponent(target.txnId)}/correction-requests`, {
        correctPhone: phone.trim(), reason: reason.trim(), evidenceAttachmentIds: proofs.map((proof) => proof.id),
        ...(master ? {} : { financeReviewerId: financeReviewer.trim() }),
      });
      setActionResult(result);
      setOutcome(result?.status === "approved" ? "已更正" : "已提交，待上一级批准和财务复核");
      setTarget(null);
      setVersion((current) => current + 1);
    } catch (error) {
      setFormError(errorText(error, "更正失败"));
    } finally {
      setBusy(false);
    }
  }

  async function withdraw(requestId: string) {
    try {
      const result = await api.post<unknown>(`${BASE}/counter-topup-reversal-requests/${encodeURIComponent(requestId)}/withdraw`, {});
      setActionResult(result);
      setOutcome("已撤回更正申请");
      setVersion((current) => current + 1);
    } catch (error) {
      setGlobalError(errorText(error, "撤回更正申请失败"));
    }
  }

  function action(row: CandidateRow) {
    if (row.correctable) {
      return <PermissionButton permissionsState={effectivePermissions} permissions={TOPUP}
        data-testid={`stored-value-counter-topup-correct-${row.txnId}`} onClick={() => choose(row)}>更正手机号</PermissionButton>;
    }
    const requestId = row.mine && row.reversalRequestStatus === "pending_approval" ? row.reversalRequestId : null;
    return (
      <>
        <span>{row.correctBlockedReason}</span>
        {requestId && <HighRiskConfirm label="撤回申请" impact="撤回后该笔更正申请作废，两边的待审单一并撤掉，之后可重新申请" irreversible={false}
          onConfirm={() => void withdraw(requestId)} permissionsState={effectivePermissions} permissions={TOPUP}
          data-testid={`stored-value-counter-topup-correction-withdraw-${row.txnId}`} />}
      </>
    );
  }

  if (rows.length === 0 && !from && !to && !outcome) return null;
  return (
    <div data-testid="stored-value-counter-topup-corrections">
      <h4>下属办错手机号的充值更正</h4>
      <p>原办理人已离职、停岗等无法办理，且这笔充值从未使用的，由其直接上级凭原收款凭据更正。</p>
      <div className="admin-inline-form">
        <label>办理日期起<input aria-label="办理日期起" type="date" value={from} onChange={(e) => setFrom(e.target.value)} /></label>
        <label>办理日期止<input aria-label="办理日期止" type="date" value={to} onChange={(e) => setTo(e.target.value)} /></label>
      </div>
      {outcome && <p role="status" data-testid="stored-value-counter-topup-correction-outcome">{outcome}</p>}
      {rows.length === 0 ? <p>{from || to ? "所选日期内没有这样的充值。" : "没有待更正的充值。"}</p> : (
        <div className="admin-table-scroll">
          <table className="admin-table">
            <thead>
              <tr><th>时间</th><th>原办理人</th><th>录错的手机号</th><th>卡</th><th>本金（元）</th><th>赠送金（元）</th><th>收款方式</th><th>POS 流水号</th>
                <th>申请状态</th><th>操作</th></tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.txnId} data-testid={`stored-value-counter-topup-correction-row-${row.txnId}`}>
                  <td>{cnDate(row.createdAt)}</td>
                  <td>{row.cashierName}</td>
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
        title="更正柜台充值的手机号"
        description={`${IMPACT}。${master ? "提交后当场更正。" : "你的直接上级批准、财务复核都通过后才更正。"}`}
        testId="stored-value-counter-topup-correction"
        submitTestId="stored-value-counter-topup-correction-submit"
        submitLabel={master ? "更正" : "提交更正申请"}
        submitting={busy}
        submitDisabled={uploading}
        error={formError}
        validate={validate}
        onSubmit={() => void requestCorrection()}
        onClose={() => setTarget(null)}
      >
        {target && <p>{target.maskedPhone ?? "—"}，本金 {yuan(target.principalCent)} 元、赠送金 {yuan(target.bonusCent)} 元，原办理人 {target.cashierName}</p>}
        <label>正确手机号<input aria-label="正确手机号" autoComplete="off" maxLength={32} value={phone} onChange={(e) => setPhone(e.target.value)} /></label>
        <label>更正理由<input aria-label="更正理由" maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        <label>原收款凭据图片<input aria-label="原收款凭据图片" type="file" accept="image/*" multiple disabled={uploading}
          onChange={(e) => { void upload(e.target.files); }} /></label>
        {proofs.map((proof) => <span key={proof.id}>{proof.name}（已上传）</span>)}
        {!master && <label>财务复核人账号<input aria-label="财务复核人账号" placeholder={target?.merchantId ? "本店财务的账号编号" : "平台侧财务的账号编号（不挂商户）"}
          value={financeReviewer} onChange={(e) => setFinanceReviewer(e.target.value)} /></label>}
      </FormModal>
    </div>
  );
}
