// 文件版本：V0.05
import React from "react";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { FormModal } from "../components/FormModal";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { PermissionButton } from "../security/Can";
import { hasPermissions } from "../security/PermissionGate";
import { StoredValueCounterTopupSection } from "./StoredValueCounterTopupSection";
import { accountFormOf } from "../adminRoutes";
import { ApiError } from "../../shared/apiError";
import type { AdminPageProps } from "../types";

// 退卡查卡接口的一张卡（后端 StoredValueRefundLookupService.StoredValueRefundCard，unwrap 已 camel 化）；手机号只给掩码。
type RefundCard = {
  accountId: string;
  customerId: string;
  maskedPhone: string | null;
  projectId: string | null;
  merchantId: string | null;
  principalCent: number;
  bonusCent: number;
  status: string;
  refundAllowed: boolean;
  refundablePrincipalCent: number;
  // 商户卡还有剩余本金的各笔充值及其生效的退款规则（467-R4）；通用卡为空。
  refundBatches: { paidAt: string; remainingPrincipalCent: number; refundAllowed: boolean; refundRatioBps: number }[];
  pendingRefundCent: number | null;
  // 通用卡最近一条冻结、解冻申请（638-R3）；商户卡为空。
  freezeRequest?: { requestId: string; action: string; status: string; mine: boolean; decisionComment: string | null } | null;
};

const LOOKUP = "/api/v1/loyalty/stored-value/refund-cards/lookup";
const REFUND = ["customer.stored_value.refund"];
const FREEZE = ["customer.stored_value.freeze"];
const STATUS_LABELS: Record<string, string> = { active: "正常", frozen: "已冻结" };
const REQUEST_PENDING = "已有待审批的申请";
const FROZEN_FIRST = "卡已冻结，先办理解冻";
const CODE_LABEL = "短信验证码 / 动态退卡码";
const yuan = (cent: number) => (cent / 100).toFixed(2);
const cardPath = (card: RefundCard, action: string) =>
  `/api/v1/loyalty/stored-value/${encodeURIComponent(card.customerId)}/${action}`;
const errorText = (error: unknown, fallback: string) => (error instanceof Error ? error.message : fallback);
const noRefundText = (card: RefundCard) => (card.principalCent > 0 ? "发卡商户不允许退款" : "没有可退本金");

// 与后端 StoredValueRefundRules 同一算法：按各笔可退剩余加权的比例，只四舍五入一次到分；连乘会超出 Number 的整数精度，用 BigInt。
function payoutCent(card: RefundCard, amountCent: number) {
  const weighted = card.refundBatches.reduce((sum, b) => sum + BigInt(b.remainingPrincipalCent) * BigInt(b.refundRatioBps), 0n);
  const denominator = BigInt(card.refundablePrincipalCent) * 10000n;
  return Number((BigInt(amountCent) * weighted * 2n + denominator) / (denominator * 2n));
}

function statusText(card: RefundCard) {
  const label = STATUS_LABELS[card.status] ?? card.status;
  const request = card.freezeRequest;
  const change = request?.action === "unfreeze" ? "解冻" : "冻结";
  if (request?.status === "pending_approval") return `${label}，${change}待审批`;
  if (request?.status === "rejected") return `${label}，${change}申请被驳回${request.decisionComment ? `，驳回意见：${request.decisionComment}` : ""}`;
  return label;
}

/**
 * 储值开卡与退卡（ADM-CUS-006）。第十八批 AZ 段第 278 条 278-R2（BSM:833「商户卡仍由发卡商户直接收款和退款」「综合体通用卡的未消费本金默认全额可退，
 * 赠送金不退现」「单张储值卡退款时如申请同时销卡，本金未退清的须拒绝销卡并明确报错」；ENUM:86「余额管理与退款均由长沙项目公司负责」）：
 * 按手机号查卡（后端按当前账号范围只列可办理的卡）；不挂商户的账号办通用卡退卡（一次退还全部本金、赠送金作废、卡关闭，应退本金由财务按原收款路径办理）；
 * 商户账号在本商户柜台办商户卡退卡（第十八批 EC 段第 467 条 467-R4：按各笔充值当时的规则退、列出各笔，填兑付凭证号）。页上有客人掩码手机号，属敏感页（PGM:687）。
 * 第十八批 BC 段第 365 条 365-R1（BSM:833「账户可冻结/解冻。」）：冻结、解冻入口也在本页，分支与退卡相同；账户关闭待退而冻结的商户卡不给解冻。
 * 第十八批 EC 段第 638 条（看-26 落实句「冻结、解冻客人通用卡必须填原因并经批准。」；规矩 36、48）：通用卡冻结、解冻填原因、直接上级批准后生效，
 * 本人可撤回；已冻结的通用卡先解冻再退卡。商户卡照旧确认后当场生效。
 * 第十八批 EC 段第 637 条（看-25 落实句「办退卡须客人短信验证码或动态码确认。」）：退卡表单最后填客人的短信验证码或动态退卡码，可由本页给客人发短信。
 * 第十八批 CT 段第 424 条 424-R4（BSM:833 第十八批裁决 79 新句「商户级卡的发行、充值……由发卡商户自行办理」）：在查卡区之前放「柜台开卡充值」
 * （StoredValueCounterTopupSection）：商户账号办本商户卡；第十八批裁决 105 A3（操作员选「服务台可办」）不挂商户的账号办综合体通用卡；柜台充值录错由
 * 办理人申请、直接上级批准后撤销（A4）。第十八批裁决 105 推出项 D5（规矩 37）：页名写明开卡充值。
 * 424-D9（J424-124 推出项，同 18CX 第 451 条「灰的、不藏」，规矩 36）：开卡区、查卡区进页即显示，不持对应码的按钮变灰提示无权限；
 * 查卡接口只认退卡码与冻结码，持其一即可查（任一码写法同 OperatingParamsPage 营业日入口）。
 */
export function StoredValueRefundPage({ api, user, setActionResult, setGlobalError, effectivePermissions, reportViewedObjects }: AdminPageProps) {
  const merchantAccount = accountFormOf(user) === "merchant";
  const heldLookupCode = [...REFUND, ...FREEZE].find((code) => hasPermissions(effectivePermissions, [code]));
  const [phone, setPhone] = React.useState("");
  const [cards, setCards] = React.useState<RefundCard[] | null>(null);
  const [loading, setLoading] = React.useState(false);
  const [selected, setSelected] = React.useState<RefundCard | null>(null);
  const [reason, setReason] = React.useState("");
  const [amount, setAmount] = React.useState("");
  const [closeAccount, setCloseAccount] = React.useState(false);
  const [voucher, setVoucher] = React.useState("");
  const [code, setCode] = React.useState("");
  const [outcome, setOutcome] = React.useState("");
  const [freezing, setFreezing] = React.useState<RefundCard | null>(null);
  const [freezeReason, setFreezeReason] = React.useState("");
  const [freezeError, setFreezeError] = React.useState("");
  // 同一请求体重试沿用同一提交编号（响应丢失后重提只认一次；客人换了验证码仍是同一笔退卡），成功后清空。
  const requestKey = React.useRef<{ body: string; key: string } | null>(null);
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => reportViewedObjects?.("customer_stored_value",
    (cards ?? []).map((card) => ({ id: card.accountId, customerId: card.customerId, merchantId: card.merchantId }))), [cards, reportViewedObjects]);

  async function search() {
    const trimmed = phone.trim();
    if (!trimmed) {
      setGlobalError("请输入完整手机号（精确匹配）");
      return;
    }
    setLoading(true);
    try {
      // AUD-020：手机号属个人信息，走请求体，不进 URL。
      setCards((await api.post<RefundCard[]>(LOOKUP, { phone: trimmed })) ?? []);
      setSelected(null);
    } catch (error) {
      setGlobalError(errorText(error, "储值卡查询失败"));
    } finally {
      setLoading(false);
    }
  }

  function choose(card: RefundCard) {
    setSelected(card);
    setReason("");
    setVoucher("");
    setCode("");
    setOutcome("");
    setAmount(yuan(card.refundablePrincipalCent));
    setCloseAccount(card.pendingRefundCent != null);
    requestKey.current = null;
  }

  async function submit(path: string, body: Record<string, unknown>,
    done: string | ((result: { requestStatus?: string | null }) => string), failed = "退卡失败") {
    const serialized = JSON.stringify([path, { ...body, verificationCode: undefined }]);
    if (requestKey.current?.body !== serialized) requestKey.current = { body: serialized, key: crypto.randomUUID() };
    setGlobalError(null);
    setFreezeError("");
    try {
      const result = await api.post<{ requestStatus?: string | null }>(path, { ...body, idempotencyKey: requestKey.current.key });
      requestKey.current = null;
      setCode("");
      setActionResult(result);
      setOutcome(typeof done === "string" ? done : done(result));
      setFreezing(null);
      await search();
    } catch (error) {
      if (error instanceof ApiError && error.detailCode === "STORED_VALUE_REFUND_CODE_INVALID") setCode("");
      (freezing ? setFreezeError : setGlobalError)(errorText(error, failed));
    }
  }

  async function sendCode(card: RefundCard) {
    setGlobalError(null);
    try {
      const sent = await api.post<{ phoneMasked: string }>(cardPath(card, "refund-code"), { projectId: card.projectId, merchantId: card.merchantId });
      setOutcome(`已发到客人手机（${sent.phoneMasked}）`);
    } catch (error) {
      setGlobalError(errorText(error, "验证码发送失败"));
    }
  }

  function requireCode(): string | null {
    const trimmed = code.trim();
    if (!trimmed) setGlobalError("请填写短信验证码或动态退卡码");
    return trimmed || null;
  }

  function codeField(card: RefundCard) {
    return (
      <>
        <span>{card.pendingRefundCent != null ? "该客人账户已关闭，请用短信验证码"
          : "其他项填好后再请客人出示。可用扫码枪扫客人手机上的退卡码；没有扫码枪时请用短信验证码"}</span>
        <PermissionButton permissionsState={effectivePermissions} permissions={REFUND} data-testid="stored-value-refund-send-code"
          onClick={() => void sendCode(card)}>给客人发短信验证码</PermissionButton>
        <label>{CODE_LABEL}<input aria-label={CODE_LABEL} autoComplete="off" maxLength={64} value={code}
          onChange={(e) => setCode(e.target.value)} /></label>
      </>
    );
  }

  function requireReason(): string | null {
    const trimmed = reason.trim();
    if (!trimmed) setGlobalError("请填写退卡原因");
    return trimmed || null;
  }

  function refundGeneral(card: RefundCard) {
    const why = requireReason();
    const verificationCode = why && requireCode();
    if (!verificationCode) return;
    void submit(cardPath(card, "refund"), { projectId: card.projectId, amountCent: card.principalCent, reason: why, closeAccount: true,
      verificationCode }, "已登记应退本金，由财务按原收款路径办理，实际退款成功才结清。");
  }

  function counterRefund(card: RefundCard) {
    const amountCent = Math.round(Number(amount) * 100);
    if (!Number.isFinite(amountCent) || amountCent <= 0 || amountCent > card.refundablePrincipalCent) {
      setGlobalError(`退还本金须大于 0 且不超过可退本金 ${yuan(card.refundablePrincipalCent)} 元`);
      return;
    }
    if (!voucher.trim()) {
      setGlobalError("请填写兑付凭证号");
      return;
    }
    const why = requireReason();
    const verificationCode = why && requireCode();
    if (!verificationCode) return;
    void submit(cardPath(card, "counter-refund"), { projectId: card.projectId, merchantId: card.merchantId, amountCent, reason: why,
      closeAccount, redemptionVoucherNo: voucher.trim(), verificationCode }, "柜台退卡已办理，款项由本商户柜台现场兑付给客人。");
  }

  function toggleFreeze(card: RefundCard, why?: string) {
    const freeze = card.status === "active";
    void submit(cardPath(card, freeze ? "freeze" : "unfreeze"), { projectId: card.projectId, merchantId: card.merchantId, reason: why },
      card.merchantId ? (freeze ? "已冻结" : "已解冻")
        : (result) => (result?.requestStatus === "approved" ? "已生效" : "已提交，等直接上级批准"),
      freeze ? "冻结失败" : "解冻失败");
  }

  function freezeAction(card: RefundCard) {
    const freeze = card.status === "active";
    if (!freeze && (card.status !== "frozen" || card.pendingRefundCent != null)) return null;
    const testId = `stored-value-${freeze ? "freeze" : "unfreeze"}-${card.accountId}`;
    if (!card.merchantId) {
      const request = card.freezeRequest?.status === "pending_approval" ? card.freezeRequest : null;
      return (
        <>
          <PermissionButton permissionsState={effectivePermissions} permissions={FREEZE} disabled={request !== null} disabledHint={REQUEST_PENDING}
            data-testid={testId} onClick={() => { setFreezeReason(""); setFreezeError(""); setFreezing(card); }}>{freeze ? "冻结" : "解冻"}</PermissionButton>
          {request && <span>{REQUEST_PENDING}</span>}
          {request?.mine && (
            <HighRiskConfirm label="撤回申请" impact="撤回后该申请作废，直接上级那边的待审单一并撤掉，之后可重新申请" irreversible={false}
              onConfirm={() => void submit(`/api/v1/loyalty/stored-value/freeze-requests/${encodeURIComponent(request.requestId)}/withdraw`, {},
                "已撤回申请", "撤回申请失败")}
              permissionsState={effectivePermissions} permissions={FREEZE} data-testid={`stored-value-freeze-withdraw-${card.accountId}`} />
          )}
        </>
      );
    }
    return (
      <HighRiskConfirm
        label={freeze ? "冻结" : "解冻"}
        impact={freeze ? "冻结后该卡暂停消费，解冻前不能使用" : "解冻后该卡恢复消费"}
        irreversible={false}
        onConfirm={() => toggleFreeze(card)}
        permissionsState={effectivePermissions}
        permissions={FREEZE}
        data-testid={testId}
      />
    );
  }

  function action(card: RefundCard) {
    if (!card.merchantId) {
      return merchantAccount ? <span>通用卡由长沙项目公司服务台退款</span>
        : <><button type="button" disabled={card.status === "frozen"} title={card.status === "frozen" ? FROZEN_FIRST : undefined}
          onClick={() => choose(card)}>办理退卡</button>{card.status === "frozen" && <span>{FROZEN_FIRST}</span>}{freezeAction(card)}</>;
    }
    if (!merchantAccount) return <span>商户卡由发卡商户退款</span>;
    return <>{card.refundAllowed ? <button type="button" onClick={() => choose(card)}>柜台退卡</button>
      : <span>{noRefundText(card)}</span>}{freezeAction(card)}</>;
  }

  const amountCent = Math.round(Number(amount) * 100);
  const pending = selected?.pendingRefundCent != null;
  const partlyRefundable = selected != null && selected.refundablePrincipalCent < selected.principalCent;

  return (
    <section data-testid="stored-value-refund-page">
      <AdminPageHeader
        title="储值开卡与退卡"
        description="按手机号查客人储值卡。综合体通用卡由长沙项目公司服务台退卡：一次退还全部剩余本金、赠送金不退现、卡关闭，应退本金由财务按原收款路径办理；也可在此为客人办综合体通用卡柜台开卡充值。商户卡由发卡商户柜台退款，按各笔充值当时的退款规则退，公示中的退场公告更有利时按公告，须填兑付凭证号；商户账号可在此为客人开本商户储值卡并登记柜台收款。申请同时销卡的须退清本金。办退卡须客人短信验证码或动态退卡码确认。柜台充值录错由办理人申请、直接上级批准后撤销；录错手机号而办理人已无法办理的，由其直接上级更正到正确的客人名下。也可在此冻结、解冻：通用卡须填原因、直接上级批准后生效，已冻结的先解冻再退卡；商户卡确认后当场生效。"
      />
      <StoredValueCounterTopupSection api={api} effectivePermissions={effectivePermissions} merchantAccount={merchantAccount}
        master={user.id === "usr_master_authority" && user.username === "master-authority"}
        reportViewedObjects={reportViewedObjects} setActionResult={setActionResult} setGlobalError={setGlobalError} />
      <div className="admin-inline-form" data-testid="stored-value-refund-search">
        <input aria-label="客人手机号" placeholder="客人手机号（完整精确匹配）" value={phone} onChange={(e) => setPhone(e.target.value)} />
        <PermissionButton permissionsState={effectivePermissions} permissions={heldLookupCode ? [heldLookupCode] : [...REFUND, ...FREEZE]}
          disabled={loading} onClick={() => void search()}>{loading ? "查询中…" : "查询"}</PermissionButton>
      </div>
      {outcome && <p role="status">{outcome}</p>}
      {cards !== null && cards.length === 0 && <p data-testid="stored-value-refund-empty">未找到当前账号可办理退卡的储值卡。</p>}
      {cards !== null && cards.length > 0 && (
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="stored-value-refund-table">
            <thead>
              <tr><th>手机号</th><th>卡类型</th><th>本金（元）</th><th>赠送金（元）</th><th>状态</th><th>退款规则</th><th>待退事项</th><th>操作</th></tr>
            </thead>
            <tbody>
              {cards.map((card) => (
                <tr key={card.accountId}>
                  <td>{card.maskedPhone ?? "—"}</td>
                  <td>{card.merchantId ? `商户卡（${card.merchantId}）` : "综合体通用卡"}</td>
                  <td>{yuan(card.principalCent)}</td>
                  <td>{yuan(card.bonusCent)}</td>
                  <td>{statusText(card)}</td>
                  <td>{!card.merchantId ? "本金全额可退，赠送金不退现"
                    : card.refundAllowed ? "按各笔充值当时的规则退" : noRefundText(card)}</td>
                  <td>{card.pendingRefundCent != null ? `账户关闭待退 ${yuan(card.pendingRefundCent)} 元` : "—"}</td>
                  <td>{action(card)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {selected && !selected.merchantId && (
        <div className="admin-form-grid" data-testid="stored-value-general-refund-form">
          <label>退卡原因<input aria-label="退卡原因" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
          {codeField(selected)}
          <HighRiskConfirm
            label="退卡"
            impact={`一次退还全部剩余本金 ${yuan(selected.principalCent)} 元，赠送金 ${yuan(selected.bonusCent)} 元作废，卡关闭`}
            precheck={() => requireReason() !== null && requireCode() !== null}
            onConfirm={() => refundGeneral(selected)}
            permissionsState={effectivePermissions}
            permissions={REFUND}
            data-testid="stored-value-general-refund-submit"
          />
        </div>
      )}
      {selected && selected.merchantId && (
        <div className="admin-form-grid" data-testid="stored-value-counter-refund-form">
          {pending && <p>账户关闭登记的待退本金 {yuan(selected.pendingRefundCent ?? 0)} 元：须一次退清全部本金并销卡。</p>}
          {!pending && (
            <ul aria-label="各笔充值的退款规则">
              {selected.refundBatches.map((b, index) => (
                <li key={index}>{new Date(b.paidAt).toLocaleString("zh-CN", { hour12: false })} 充值：剩余本金 {yuan(b.remainingPrincipalCent)} 元，{b.refundAllowed ? `可退 ${b.refundRatioBps / 100}%` : "不可退"}</li>
              ))}
            </ul>
          )}
          <label>退还本金（元）<input aria-label="退还本金（元）" type="number" min="0" step="0.01" value={amount}
            disabled={pending} onChange={(e) => setAmount(e.target.value)} /></label>
          <span>实退 {selected.pendingRefundCent != null ? yuan(selected.pendingRefundCent)
            : Number.isFinite(amountCent) ? yuan(payoutCent(selected, amountCent)) : "—"} 元</span>
          <label>同时销卡<input aria-label="同时销卡" type="checkbox" checked={closeAccount} disabled={pending || partlyRefundable}
            onChange={(e) => setCloseAccount(e.target.checked)} /></label>
          {partlyRefundable && <span>有不可退的本金，不能销卡</span>}
          <label>兑付凭证号<input aria-label="兑付凭证号" value={voucher} onChange={(e) => setVoucher(e.target.value)} /></label>
          <label>退卡原因<input aria-label="退卡原因" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
          {codeField(selected)}
          <PermissionButton permissionsState={effectivePermissions} permissions={REFUND} data-testid="stored-value-counter-refund-submit"
            onClick={() => counterRefund(selected)}>确认柜台退卡</PermissionButton>
        </div>
      )}
      <FormModal
        open={freezing !== null}
        title={`${freezing?.status === "frozen" ? "解冻" : "冻结"}客人通用卡`}
        description={freezing?.status === "frozen" ? "直接上级批准后生效，批准前该卡仍为冻结。" : "直接上级批准后生效，批准前该卡照常使用。"}
        testId="stored-value-freeze-form"
        submitTestId="stored-value-freeze-submit"
        submitLabel="提交申请"
        error={freezeError}
        validate={() => (freezeReason.trim() ? null : "请填写原因")}
        onSubmit={() => freezing && toggleFreeze(freezing, freezeReason.trim())}
        onClose={() => setFreezing(null)}
      >
        <label>原因<input aria-label={freezing?.status === "frozen" ? "解冻原因" : "冻结原因"} maxLength={500} value={freezeReason}
          onChange={(e) => setFreezeReason(e.target.value)} /></label>
      </FormModal>
    </section>
  );
}
