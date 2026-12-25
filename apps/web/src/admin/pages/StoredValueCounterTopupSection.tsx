// 文件版本：V0.03
import React from "react";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { ApiError } from "../../shared/apiError";
import { PermissionButton } from "../security/Can";
import { hasPermissions } from "../security/PermissionGate";
import { StoredValueCounterTopupCorrectionList } from "./StoredValueCounterTopupCorrectionList";
import { StoredValueCounterTopupReversalList } from "./StoredValueCounterTopupReversalList";
import type { AdminPageProps } from "../types";

// 充值前规则与发卡状态（后端 getStoredValueCounterTopupRules，unwrap 已 camel 化）与开卡充值返回的充值流水。
type IssuanceStatus = "issuable" | "issuance_disabled" | "platform_majority" | "bar_merchant" | null;
type CounterTopupRules = { bonusBps: number; consumeOrderText: string; bonusRuleText: string; refundRuleText: string; refundAllowed: boolean;
  refundRatioBps: number | null; issuanceStatus?: IssuanceStatus; counterTopupBlockedReason?: string | null };
type CounterTopupResult = { principalCent: number; bonusCent: number; balanceAfterCent: number };
type TopupProject = { projectId: string; projectName: string };

const RULES = "/api/v1/loyalty/stored-value/counter-topup-rules";
const TOPUP = "/api/v1/loyalty/stored-value/counter-topup";
const PROJECTS = "/api/v1/loyalty/stored-value/counter-topup-projects";
const TOPUP_PERMISSION = ["customer.stored_value.topup"];
// 第十八批裁决 105 推出项 D7（规矩 36）：商户卡发不了的原因，进开卡区即写明。
const ISSUANCE_BLOCKED: Partial<Record<string, string>> = {
  issuance_disabled: "本店未开通商户卡发卡",
  platform_majority: "平台方合计持股过半，不得发行商户级卡",
};
const PAYMENT_LABELS: Record<string, string> = { cash: "现金", pos: "POS 刷卡" };
const yuan = (cent: number) => (cent / 100).toFixed(2);
// 掩码同本页退卡查卡显示（前 3 后 4）。
const maskPhone = (phone: string) => (phone.length >= 7 ? `${phone.slice(0, 3)}****${phone.slice(-4)}` : phone);

// 第十八批裁决 105 推出项 D1（规矩 19）：手机号未注册或账户不可用时显示后端原话，不被通用 404 文案盖掉（写法同 BarOrdersPage.backendForbiddenReason）。
function topupErrorText(error: unknown) {
  if (error instanceof ApiError && (error.detailCode === "CUSTOMER_NOT_FOUND" || error.detailCode === "COUNTER_TOPUP_OWNER_FORBIDDEN")) {
    try {
      const message = (JSON.parse(error.detail.raw ?? "") as { message?: unknown }).message;
      if (typeof message === "string" && message) return message;
    } catch {
      // 非 JSON 照通用文案。
    }
  }
  return error instanceof Error ? error.message : "开卡充值失败";
}

/**
 * 储值开卡与退卡页（ADM-CUS-006）的「柜台开卡充值」。第十八批 CT 段第 424 条 424-R4（BSM:833 第十八批裁决 79 新句「商户级卡的发行、充值……由发卡商户
 * 自行办理」「商户卡仍由发卡商户直接收款和退款」「商户级卡是否可退、退多少比例由发卡商户自设规则（可设为不可退）」；BSM:1066、ENUM:107「现金（记收款人）、
 * POS（记流水号+收款人）」；ENUM:86「储值卡的消费扣款顺序、赠送金的性质与退卡口径，须在客人充值之前告知。」；PGM:303）：先读将办的卡的规则给员工向客人说明，
 * 读不到不许提交；手机号走请求体；收款人由后端取当前操作人；同一请求体重试沿用同一提交编号。
 * 第十八批裁决 105：A3（操作员选「服务台可办」）不挂商户的账号办综合体通用卡，先选可办综合体（只有一个自动选中）再读该综合体规则，提交带综合体；
 * 挂商户的账号办本商户卡。D6（BSM:581～582）「＋柜台开卡充值」→ 分步弹窗 → 确认页列出手机号（掩码）、金额、收款方式、POS 流水号、本笔赠送金 → 确认提交，
 * 失败在弹窗内显示、弹窗留开；D7 商户卡进开卡区即知发卡状态，发不了的按钮变灰；D8 写明当前充值赠送；判-7 酒吧商户不发行商户级卡，开卡区不出。
 * A4：下方列本人近期办理的柜台充值，录错的申请撤销（StoredValueCounterTopupReversalList）；第 1184 条：再下方列下属办错手机号、待其直接上级更正的。
 * 424-D9（J424-124 推出项，同 18CX 第 451 条「灰的、不藏」，规矩 36）：不持充值码只显示标题与变灰的开卡充值按钮，不读可办综合体、规则与本人办理列表。
 */
export function StoredValueCounterTopupSection({ api, effectivePermissions, setActionResult, setGlobalError, reportViewedObjects, merchantAccount, master }:
  Pick<AdminPageProps, "api" | "effectivePermissions" | "setActionResult" | "setGlobalError" | "reportViewedObjects"> & { merchantAccount: boolean; master: boolean }) {
  const [projects, setProjects] = React.useState<TopupProject[]>([]);
  const [projectId, setProjectId] = React.useState("");
  const [rules, setRules] = React.useState<CounterTopupRules | null>(null);
  const [rulesError, setRulesError] = React.useState(false);
  const [open, setOpen] = React.useState(false);
  const [phone, setPhone] = React.useState("");
  const [amount, setAmount] = React.useState("");
  const [method, setMethod] = React.useState("cash");
  const [posNo, setPosNo] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [flowError, setFlowError] = React.useState("");
  const [done, setDone] = React.useState("");
  const [reloadKey, setReloadKey] = React.useState(0);
  const requestKey = React.useRef<{ body: string; key: string } | null>(null);
  const allowed = hasPermissions(effectivePermissions, TOPUP_PERMISSION);

  // 不挂商户的账号先读可办通用卡的综合体（unwrap 已取出 data.items）；读接口对非数组返回容错。
  React.useEffect(() => {
    if (merchantAccount || !allowed) return;
    let active = true;
    api.get<TopupProject[]>(PROJECTS)
      .then((data) => {
        if (!active) return;
        const items = Array.isArray(data) ? data : [];
        setProjects(items);
        if (items.length === 1) setProjectId(items[0]!.projectId);
      })
      .catch((error: unknown) => { if (active) setGlobalError(error instanceof Error ? error.message : "可办综合体读取失败"); });
    return () => { active = false; };
  }, [api, merchantAccount, allowed, setGlobalError]);

  React.useEffect(() => {
    if (!allowed || (!merchantAccount && !projectId)) return;
    let active = true;
    setRules(null);
    setRulesError(false);
    api.get<CounterTopupRules>(merchantAccount ? RULES : `${RULES}?project_id=${encodeURIComponent(projectId)}`)
      .then((value) => { if (active) setRules(value); })
      .catch(() => { if (active) setRulesError(true); });
    return () => { active = false; };
  }, [api, merchantAccount, allowed, projectId]);

  // 判-7（12-01「酒吧没有商户卡」）：酒吧商户开卡区与本人办理列表都不出。
  if (rules?.issuanceStatus === "bar_merchant") return null;

  const blocked = rules?.counterTopupBlockedReason
    ?? (merchantAccount && rules?.issuanceStatus ? ISSUANCE_BLOCKED[rules.issuanceStatus] : undefined);
  const amountCent = Math.round(Number(amount) * 100);
  const bonusBps = rules?.bonusBps ?? 0;
  const bonusCent = Number.isFinite(amountCent) && amountCent > 0 ? Math.round((amountCent * bonusBps) / 10000) : 0;
  const pct = String(bonusBps / 100);
  const who = merchantAccount ? "本店" : "该综合体";

  function openFlow() {
    setFlowError("");
    setDone("");
    setOpen(true);
  }

  async function submit() {
    const body = { phone: phone.trim(), amountCent, paymentMethod: method, ...(merchantAccount ? {} : { projectId }),
      ...(method === "pos" ? { posTransactionNo: posNo.trim() } : {}) };
    const serialized = JSON.stringify(body);
    if (requestKey.current?.body !== serialized) requestKey.current = { body: serialized, key: crypto.randomUUID() };
    setBusy(true);
    setFlowError("");
    try {
      const result = await api.post<CounterTopupResult>(TOPUP, { ...body, idempotencyKey: requestKey.current.key });
      requestKey.current = null;
      setActionResult(result);
      setDone(`已办理：本金 ${yuan(result.principalCent)} 元、赠送金 ${yuan(result.bonusCent)} 元，卡内余额 ${yuan(result.balanceAfterCent)} 元`);
      setOpen(false);
      setPhone("");
      setAmount("");
      setMethod("cash");
      setPosNo("");
      setReloadKey((value) => value + 1);
    } catch (error) {
      setFlowError(topupErrorText(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="admin-form-grid" data-testid="stored-value-counter-topup">
      <h3>柜台开卡充值 · {merchantAccount ? "本店商户卡" : "综合体通用卡"}</h3>
      {allowed && !merchantAccount && (
        <label>办理综合体<select aria-label="办理综合体" value={projectId} onChange={(e) => setProjectId(e.target.value)}>
          <option value="">请选择综合体</option>
          {projects.map((project) => <option key={project.projectId} value={project.projectId}>{project.projectName}</option>)}
        </select></label>
      )}
      {allowed && <div data-testid="stored-value-counter-topup-rules">
        {rules ? (
          <>
            <p>充值前请向客人说明：</p>
            <p data-testid="stored-value-counter-topup-bonus">{bonusBps > 0
              ? `${who}当前充值赠送 ${pct}%（充 100 元送 ${pct} 元）` : `${who}当前无充值赠送`}</p>
            <p>扣款顺序：{rules.consumeOrderText}</p>
            <p>赠送金：{rules.bonusRuleText}</p>
            <p>退卡：{!merchantAccount ? rules.refundRuleText : rules.refundAllowed
              ? `退卡按本店规则退回未消费本金的 ${(rules.refundRatioBps ?? 10000) / 100}%，赠送金不退现`
              : "本店储值卡不可退"}</p>
          </>
        ) : rulesError ? <p>充值规则读不到，读到规则后才能充值</p>
          : !merchantAccount && !projectId ? <p>请先选择办理综合体</p> : <p>正在读取储值卡规则…</p>}
      </div>}
      {blocked && <p data-testid="stored-value-counter-topup-issuance">{blocked}</p>}
      <PermissionButton permissionsState={effectivePermissions} permissions={TOPUP_PERMISSION} disabled={!rules || Boolean(blocked)}
        data-testid="stored-value-counter-topup-open" onClick={openFlow}>＋柜台开卡充值</PermissionButton>
      {done && <p data-testid="stored-value-counter-topup-done">{done}</p>}
      <GuidedFlowModal
        open={open}
        title="柜台开卡充值"
        testId="stored-value-counter-topup-flow"
        submitTestId="stored-value-counter-topup-submit"
        submitLabel="确认开卡充值"
        submitting={busy}
        error={flowError}
        onClose={() => setOpen(false)}
        onSubmit={() => void submit()}
        steps={[
          {
            title: "客人与金额",
            content: (
              <>
                <label>客人手机号（须已在客人端注册）<input aria-label="开卡充值手机号" value={phone} onChange={(e) => setPhone(e.target.value)} /></label>
                <label>充值金额（元）<input aria-label="充值金额（元）" type="number" min="0" step="0.01" value={amount}
                  onChange={(e) => setAmount(e.target.value)} /></label>
              </>
            ),
            validate: () => (!phone.trim() ? "请输入客人手机号（完整精确匹配）"
              : !Number.isFinite(amountCent) || amountCent <= 0 ? "充值金额须大于 0" : null),
          },
          {
            title: "收款",
            content: (
              <>
                <label>收款方式<select aria-label="收款方式" value={method} onChange={(e) => setMethod(e.target.value)}>
                  <option value="cash">现金</option>
                  <option value="pos">POS 刷卡</option>
                </select></label>
                {method === "pos" && (
                  <label>POS 流水号<input aria-label="POS 流水号" required value={posNo} onChange={(e) => setPosNo(e.target.value)} /></label>
                )}
              </>
            ),
            validate: () => (method === "pos" && !posNo.trim() ? "请填写 POS 流水号" : null),
          },
        ]}
        summary={[
          { label: "客人手机号", value: maskPhone(phone.trim()) },
          { label: "充值金额", value: `${yuan(amountCent)} 元` },
          { label: "收款方式", value: PAYMENT_LABELS[method] ?? method },
          ...(method === "pos" ? [{ label: "POS 流水号", value: posNo.trim() }] : []),
          { label: "本笔赠送金", value: `${yuan(bonusCent)} 元` },
        ]}
      />
      {allowed && <StoredValueCounterTopupReversalList api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult}
        setGlobalError={setGlobalError} reportViewedObjects={reportViewedObjects} reloadKey={reloadKey} />}
      {allowed && <StoredValueCounterTopupCorrectionList api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult}
        setGlobalError={setGlobalError} reportViewedObjects={reportViewedObjects} reloadKey={reloadKey} master={master} />}
    </div>
  );
}
