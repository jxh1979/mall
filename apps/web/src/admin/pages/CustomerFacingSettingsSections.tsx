// 文件版本：V0.08
import React from "react";
import { ApiError } from "../../shared/apiError";
import { cnDate } from "../components/RowDetailDrawer";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps } from "../types";

// ROOT-03 B 段券与展示组：客人端相关的四块后台配置，分别嵌在既有页面里（不新增后台页）。
type SectionProps = Pick<AdminPageProps, "api" | "setActionResult" | "setGlobalError" | "effectivePermissions">;

function errorText(err: unknown, fallback: string): string {
  return err instanceof Error ? err.message : fallback;
}

function wholeNumber(value: string): number | null {
  const n = Number(value);
  return value.trim() !== "" && Number.isInteger(n) && n >= 1 ? n : null;
}

type ExitNoticePolicy = { publishDays?: number; minDays?: number; maxDays?: number };
const EXIT_POLICY_PATH = "/api/v1/loyalty/stored-value/merchant-card-exit-notice-policy";

/** ROOT-03-R31（ENUM 第 86 行「公示期不少于后台配置的天数（业务参数，全平台统一可配，须同时配置上下限）」）：储值规则配置页内。 */
export function ExitNoticePolicySection({ api, setActionResult, setGlobalError, effectivePermissions }: SectionProps) {
  const [current, setCurrent] = React.useState<ExitNoticePolicy | null | undefined>(undefined);
  const [days, setDays] = React.useState("");
  const [minDays, setMinDays] = React.useState("");
  const [maxDays, setMaxDays] = React.useState("");
  const [reason, setReason] = React.useState("");

  async function load() {
    try {
      const policy = await api.get<ExitNoticePolicy | null>(EXIT_POLICY_PATH);
      setCurrent(policy ?? null);
      if (policy) {
        setDays(String(policy.publishDays ?? ""));
        setMinDays(String(policy.minDays ?? ""));
        setMaxDays(String(policy.maxDays ?? ""));
      }
    } catch (err) {
      setGlobalError(errorText(err, "退出公示天数读取失败"));
    }
  }

  async function save() {
    const value = wholeNumber(days);
    const min = wholeNumber(minDays);
    const max = wholeNumber(maxDays);
    if (value === null || min === null || max === null || min > value || value > max) {
      setGlobalError("公示天数与上下限须同时填写（整数天，下限不小于 1），天数须在上下限之间");
      return;
    }
    try {
      await api.post(EXIT_POLICY_PATH, { publishDays: value, minDays: min, maxDays: max, reason: reason.trim() || null });
      setActionResult({ action: "stored_value_exit_notice_policy_saved", publishDays: value, minDays: min, maxDays: max });
      void load();
    } catch (err) {
      setGlobalError(errorText(err, "退出公示天数保存失败"));
    }
  }

  return (
    <>
      <h3>商户级储值卡退出公示天数（全平台统一；须同时配置上下限；未配置前商户不能发布退出公告）</h3>
      <div className="admin-form-grid" data-testid="stored-value-exit-notice-policy-form">
        <button type="button" data-testid="stored-value-exit-notice-policy-query" onClick={() => void load()}>查询公示天数</button>
        <span className="admin-muted-action" data-testid="stored-value-exit-notice-policy-current">
          {current === undefined ? "未查询" : current === null ? "尚未配置" : `当前：不少于 ${current.publishDays} 天，下限 ${current.minDays} 天，上限 ${current.maxDays} 天`}
        </span>
        <label>公示天数<input aria-label="退出公示天数" type="number" min="1" value={days} onChange={(e) => setDays(e.target.value)} /></label>
        <label>下限（天）<input aria-label="退出公示天数下限" type="number" min="1" value={minDays} onChange={(e) => setMinDays(e.target.value)} /></label>
        <label>上限（天）<input aria-label="退出公示天数上限" type="number" min="1" value={maxDays} onChange={(e) => setMaxDays(e.target.value)} /></label>
        <label>配置缘由<input aria-label="退出公示天数配置缘由" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={["customer.stored_value.refund"]}
          data-testid="stored-value-exit-notice-policy-save" onClick={() => void save()}>保存公示天数</PermissionButton>
      </div>
    </>
  );
}

type ReminderPolicy = { projectId?: string; remindHours?: number; minHours?: number | null; maxHours?: number | null };

/** ROOT-03 clients-R10（BSM 第 1596 行「出厂默认到期前二十四小时，须同时配置上下限」，按项目）：票务策略页内。 */
export function TicketExpiryReminderSection({ api, setActionResult, setGlobalError, effectivePermissions }: SectionProps) {
  const [projectId, setProjectId] = React.useState("");
  const [current, setCurrent] = React.useState<ReminderPolicy | null>(null);
  const [hours, setHours] = React.useState("");
  const [minHours, setMinHours] = React.useState("");
  const [maxHours, setMaxHours] = React.useState("");

  function path(): string {
    return `/api/v1/ticketing/expiry-reminder-policies/${encodeURIComponent(projectId.trim())}`;
  }

  async function load() {
    if (!projectId.trim()) { setGlobalError("请先填写综合体项目编号"); return; }
    try {
      const policy = await api.get<ReminderPolicy>(path());
      setCurrent(policy ?? null);
      setHours(String(policy?.remindHours ?? ""));
      setMinHours(policy?.minHours == null ? "" : String(policy.minHours));
      setMaxHours(policy?.maxHours == null ? "" : String(policy.maxHours));
    } catch (err) {
      setGlobalError(errorText(err, "到期提醒参数读取失败"));
    }
  }

  async function save() {
    const value = wholeNumber(hours);
    const min = wholeNumber(minHours);
    const max = wholeNumber(maxHours);
    if (!projectId.trim()) { setGlobalError("请先填写综合体项目编号"); return; }
    if (value === null || min === null || max === null || min > value || value > max) {
      setGlobalError("提前小时数与上下限须同时填写（整数小时，下限不小于 1），小时数须在上下限之间");
      return;
    }
    try {
      await api.put(path(), { remindHours: value, minHours: min, maxHours: max });
      setActionResult({ action: "ticket_expiry_reminder_policy_saved", projectId: projectId.trim(), remindHours: value, minHours: min, maxHours: max });
      void load();
    } catch (err) {
      setGlobalError(errorText(err, "到期提醒参数保存失败"));
    }
  }

  return (
    <div className="admin-preview" data-testid="ticket-expiry-reminder-policy">
      <strong>未核销票到期提醒（按项目；出厂到期前 24 小时；须同时配置上下限）：</strong>
      客人官方 App / 小程序在票到期前按此提前量弹出提醒，客人不能关闭此类提醒。
      <div className="admin-form-grid" style={{ marginTop: 8 }}>
        <label>项目编号<input aria-label="到期提醒项目编号" value={projectId} onChange={(e) => setProjectId(e.target.value)} /></label>
        <button type="button" data-testid="ticket-expiry-reminder-query" onClick={() => void load()}>查询</button>
        <span className="admin-muted-action" data-testid="ticket-expiry-reminder-current">
          {current ? `当前：到期前 ${current.remindHours} 小时${current.minHours == null ? "（出厂值，上下限未配置）" : `，下限 ${current.minHours}、上限 ${current.maxHours} 小时`}` : "未查询"}
        </span>
        <label>提前小时数<input aria-label="到期提醒提前小时数" type="number" min="1" value={hours} onChange={(e) => setHours(e.target.value)} /></label>
        <label>下限（小时）<input aria-label="到期提醒下限" type="number" min="1" value={minHours} onChange={(e) => setMinHours(e.target.value)} /></label>
        <label>上限（小时）<input aria-label="到期提醒上限" type="number" min="1" value={maxHours} onChange={(e) => setMaxHours(e.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={["ticket.product.manage"]}
          data-testid="ticket-expiry-reminder-save" onClick={() => void save()}>保存到期提醒</PermissionButton>
      </div>
    </div>
  );
}

type ArrivalReminderPolicy = { projectId?: string; remindMinutes?: number; minMinutes?: number | null; maxMinutes?: number | null };

/** 第十四批 OBS-13-03（BSM 第 1596 行「最晚到店时间前提醒（提前量业务参数，按项目可配，出厂默认 30 分钟，须同时配置上下限）」）：票务策略页内。 */
export function BarArrivalReminderSection({ api, setActionResult, setGlobalError, effectivePermissions }: SectionProps) {
  const [projectId, setProjectId] = React.useState("");
  const [current, setCurrent] = React.useState<ArrivalReminderPolicy | null>(null);
  const [minutes, setMinutes] = React.useState("");
  const [minMinutes, setMinMinutes] = React.useState("");
  const [maxMinutes, setMaxMinutes] = React.useState("");

  function path(): string {
    return `/api/v1/bar/arrival-reminder-policies/${encodeURIComponent(projectId.trim())}`;
  }

  async function load() {
    if (!projectId.trim()) { setGlobalError("请先填写综合体项目编号"); return; }
    try {
      const policy = await api.get<ArrivalReminderPolicy>(path());
      setCurrent(policy ?? null);
      setMinutes(String(policy?.remindMinutes ?? ""));
      setMinMinutes(policy?.minMinutes == null ? "" : String(policy.minMinutes));
      setMaxMinutes(policy?.maxMinutes == null ? "" : String(policy.maxMinutes));
    } catch (err) {
      setGlobalError(errorText(err, "最晚到店前提醒参数读取失败"));
    }
  }

  async function save() {
    const value = wholeNumber(minutes);
    const min = wholeNumber(minMinutes);
    const max = wholeNumber(maxMinutes);
    if (!projectId.trim()) { setGlobalError("请先填写综合体项目编号"); return; }
    if (value === null || min === null || max === null || min > value || value > max) {
      setGlobalError("提前分钟数与上下限须同时填写（整数分钟，下限不小于 1），分钟数须在上下限之间");
      return;
    }
    try {
      await api.put(path(), { remindMinutes: value, minMinutes: min, maxMinutes: max });
      setActionResult(`已保存最晚到店前提醒：项目 ${projectId.trim()}，最晚到店前 ${value} 分钟（下限 ${min}、上限 ${max} 分钟）`);
      void load();
    } catch (err) {
      setGlobalError(errorText(err, "最晚到店前提醒参数保存失败"));
    }
  }

  return (
    <div className="admin-preview" data-testid="bar-arrival-reminder-policy">
      <strong>最晚到店前提醒（按项目；出厂提前 30 分钟；须同时配置上下限）：</strong>
      订台仍占着台位的，在最晚到店时间前按此提前量给客人发短信提醒。
      <div className="admin-form-grid" style={{ marginTop: 8 }}>
        <label>项目编号<input aria-label="到店前提醒项目编号" value={projectId} onChange={(e) => setProjectId(e.target.value)} /></label>
        <button type="button" data-testid="bar-arrival-reminder-query" onClick={() => void load()}>查询</button>
        <span className="admin-muted-action" data-testid="bar-arrival-reminder-current">
          {current ? `当前：最晚到店前 ${current.remindMinutes} 分钟${current.minMinutes == null ? "（出厂值，上下限未配置）" : `，下限 ${current.minMinutes}、上限 ${current.maxMinutes} 分钟`}` : "未查询"}
        </span>
        <label>最晚到店前提醒（分钟）<input aria-label="最晚到店前提醒（分钟）" type="number" min="1" value={minutes} onChange={(e) => setMinutes(e.target.value)} /></label>
        <label>下限<input aria-label="到店前提醒下限" type="number" min="1" value={minMinutes} onChange={(e) => setMinMinutes(e.target.value)} /></label>
        <label>上限<input aria-label="到店前提醒上限" type="number" min="1" value={maxMinutes} onChange={(e) => setMaxMinutes(e.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={["bar.reservation.manage"]}
          data-testid="bar-arrival-reminder-save" onClick={() => void save()}>保存到店前提醒</PermissionButton>
      </div>
    </div>
  );
}

type PaymentLimit = { limitMinutes?: number; minMinutes?: number; maxMinutes?: number };
const PAYMENT_LIMIT_PATH = "/api/v1/ticketing/payment-limit";

/** 第 1101 条（ENUM:40「支付时限为业务参数，全平台统一可配，出厂默认 5 分钟，上下限出厂为 1 至 30 分钟」）：票务策略页内。 */
export function TicketPaymentLimitSection({ api, setActionResult, setGlobalError, effectivePermissions }: SectionProps) {
  const [minutes, setMinutes] = React.useState("");
  const [minMinutes, setMinMinutes] = React.useState("");
  const [maxMinutes, setMaxMinutes] = React.useState("");
  const [reason, setReason] = React.useState("");

  React.useEffect(() => {
    api.get<PaymentLimit>(PAYMENT_LIMIT_PATH).then((limit) => {
      setMinutes(String(limit?.limitMinutes ?? ""));
      setMinMinutes(String(limit?.minMinutes ?? ""));
      setMaxMinutes(String(limit?.maxMinutes ?? ""));
    }).catch((err: unknown) => setGlobalError(errorText(err, "下单支付时限读取失败")));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [api]);

  async function save() {
    setGlobalError(null);
    const value = wholeNumber(minutes);
    const min = wholeNumber(minMinutes);
    const max = wholeNumber(maxMinutes);
    if (value === null || min === null || max === null || min > value || value > max) {
      setGlobalError("支付时限与上下限须同时填写（整数分钟，下限不小于 1），支付时限须在上下限之间");
      return;
    }
    if (!reason.trim()) { setGlobalError("请填写修改缘由"); return; }
    try {
      await api.put(PAYMENT_LIMIT_PATH, { limitMinutes: value, minMinutes: min, maxMinutes: max, reason: reason.trim() });
      setActionResult(`已保存下单支付时限：${value} 分钟（下限 ${min}、上限 ${max} 分钟）`);
      setReason("");
    } catch (err) {
      setGlobalError(errorText(err, "下单支付时限保存失败"));
    }
  }

  return (
    <div className="admin-preview" data-testid="ticket-payment-limit">
      <strong>下单支付时限（全平台统一；出厂 5 分钟，上下限 1 至 30 分钟）：</strong>
      门票下单后超过这个时间没付款，系统自动关单并放回库存。
      <div className="admin-form-grid" style={{ marginTop: 8 }}>
        <label>支付时限（分钟）<input aria-label="下单支付时限（分钟）" type="number" min="1" value={minutes} onChange={(e) => setMinutes(e.target.value)} /></label>
        <label>下限（分钟）<input aria-label="支付时限下限（分钟）" type="number" min="1" value={minMinutes} onChange={(e) => setMinMinutes(e.target.value)} /></label>
        <label>上限（分钟）<input aria-label="支付时限上限（分钟）" type="number" min="1" value={maxMinutes} onChange={(e) => setMaxMinutes(e.target.value)} /></label>
        <label>修改缘由<input aria-label="支付时限修改缘由" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={["ticket.product.manage"]}
          data-testid="ticket-payment-limit-save" onClick={() => void save()}>保存支付时限</PermissionButton>
      </div>
    </div>
  );
}

type ExitNotice = {
  id: string; merchantName?: string; useUntil?: string; refundable?: boolean; refundRatioBps?: number;
  refundMethod?: string; refundContact?: string; publishUntil?: string;
};
const MY_NOTICES_PATH = "/api/v1/merchant-portal/card-exit-notices";

/** ROOT-03-R31＋第十三批裁决第 2 条「商户在商户门户自行发公告，平台只校验公示天数，不影响退租流程」：商户专区「我的合同」页内。 */
export function MerchantCardExitNoticeSection({ api, setActionResult, setGlobalError, effectivePermissions }: SectionProps) {
  const [notices, setNotices] = React.useState<ExitNotice[] | null>(null);
  const [useUntil, setUseUntil] = React.useState("");
  const [refundable, setRefundable] = React.useState(true);
  const [refundPct, setRefundPct] = React.useState("100");
  const [refundMethod, setRefundMethod] = React.useState("");
  const [refundContact, setRefundContact] = React.useState("");
  const [publishUntil, setPublishUntil] = React.useState("");

  async function load() {
    try {
      setNotices(await api.get<ExitNotice[]>(MY_NOTICES_PATH) ?? []);
    } catch (err) {
      setGlobalError(errorText(err, "退出公告读取失败"));
    }
  }

  async function publish() {
    const pct = Number(refundPct);
    if (!useUntil || !publishUntil || !refundMethod.trim() || !refundContact.trim() || !Number.isFinite(pct) || pct < 0 || pct > 100) {
      setGlobalError("请写明可用到哪天、能否退、退款比例（0-100%）、怎么退、找谁退，以及公示截止日");
      return;
    }
    try {
      await api.post(MY_NOTICES_PATH, {
        useUntil, refundable, refundRatioBps: Math.round(pct * 100), refundMethod: refundMethod.trim(),
        refundContact: refundContact.trim(), publishUntil,
      });
      setActionResult({ action: "merchant_card_exit_notice_published", useUntil, publishUntil });
      void load();
    } catch (err) {
      setGlobalError(errorText(err, "退出公告发布失败"));
    }
  }

  return (
    <>
      <h3>储值卡退出公告（本商户退租、合同终止或被清退前提前公告持卡客人；客人 App / 小程序同步展示，店面也须张贴）</h3>
      <div className="admin-form-grid" data-testid="merchant-card-exit-notice-form">
        <label>可用至<input aria-label="储值卡可用至" type="date" value={useUntil} onChange={(e) => setUseUntil(e.target.value)} /></label>
        <label>能否退
          <select aria-label="储值卡能否退" value={refundable ? "yes" : "no"} onChange={(e) => setRefundable(e.target.value === "yes")}>
            <option value="yes">可退</option>
            <option value="no">不可退</option>
          </select>
        </label>
        <label>退款比例(%)<input aria-label="储值卡退款比例" type="number" min="0" max="100" value={refundPct} onChange={(e) => setRefundPct(e.target.value)} /></label>
        <label>怎么退<input aria-label="储值卡怎么退" value={refundMethod} onChange={(e) => setRefundMethod(e.target.value)} /></label>
        <label>找谁退<input aria-label="储值卡找谁退" value={refundContact} onChange={(e) => setRefundContact(e.target.value)} /></label>
        <label>公示截止日<input aria-label="退出公告公示截止日" type="date" value={publishUntil} onChange={(e) => setPublishUntil(e.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={["merchant.portal.card_exit_notice.publish"]}
          data-testid="merchant-card-exit-notice-publish" onClick={() => void publish()}>发布退出公告</PermissionButton>
        <button type="button" data-testid="merchant-card-exit-notice-list" onClick={() => void load()}>查看已发布公告</button>
      </div>
      {notices && (
        <ul data-testid="merchant-card-exit-notices">
          {notices.length === 0 ? <li>暂无已发布的退出公告</li> : notices.map((n) => (
            <li key={n.id}>可用至 {n.useUntil}；{n.refundable ? `可退 ${(Number(n.refundRatioBps ?? 0) / 100).toFixed(0)}%` : "不可退"}；
              怎么退：{n.refundMethod}；找谁退：{n.refundContact}；公示至 {n.publishUntil}</li>
          ))}
        </ul>
      )}
    </>
  );
}

type HomeContent = { intro?: string; announcement?: string; publishedAt?: string;
  draftIntro?: string | null; draftAnnouncement?: string | null; draftSubmittedBy?: string | null; draftSubmittedByName?: string | null;
  draftSubmittedAt?: string | null; draftReviewStatus?: string | null; draftReviewComment?: string | null };

// 第十八批 CW 段第 430 条 430-R1（推出项 §1 第 2 处；ENUM:282 待审批、已批准、已驳回）：这份待审原文那次送审到了哪一步。
const REVIEW_PROGRESS: Record<string, string> = {
  pending_review: "待审批",
  approved: "已批准，提交人原样点「提交发布」即上线",
  rejected: "已驳回",
};

/**
 * ROOT-03 clients-R9（BSM 第 857 行）＋第十三批裁决第 5 条「运营编辑后走审批，批准才对客人展示」：场地营业时间页内。
 * 首次提交即建复核单；上级在「治理 → 主管复核与违规阻断」批准后，原样再提交一次才对客人展示。
 */
export function CustomerHomeContentSection({ api, user, setActionResult, setGlobalError, effectivePermissions }: SectionProps & Pick<AdminPageProps, "user">) {
  const [projectId, setProjectId] = React.useState("");
  const [published, setPublished] = React.useState<HomeContent | null | undefined>(undefined);
  const [intro, setIntro] = React.useState("");
  const [announcement, setAnnouncement] = React.useState("");
  const [note, setNote] = React.useState("");
  // 第十八批 DJ 段第 566 条 566-R2（PGM:303「同一个操作被重复提交，系统只认一次」）：提交发布、撤回请求进行中按钮禁用，连点只发一次。
  const [busy, setBusy] = React.useState(false);
  // 第 559 条 559-R2（规矩 3：最高权限「不需要任何人批准，可以直接操作」）：最高权限本人提交即发布。
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";

  function base(): string {
    return `/api/v1/home-contents/${encodeURIComponent(projectId.trim())}`;
  }

  async function load() {
    if (!projectId.trim()) { setGlobalError("请先填写综合体项目编号"); return; }
    try {
      const content = await api.get<HomeContent | null>(base());
      setPublished(content ?? null);
      // 第十八批 CW 段第 430 条 430-R1（第十三批裁决第 5 条；M724-F16「批准只能被「被拦下的那次提交的同样内容」用掉」）：有待审原文就填回待审原文，
      // 编辑人获批后原样提交即可，不用逐字重打；没有才填已发布内容。
      const draft = Boolean(content?.draftIntro);
      setIntro((draft ? content?.draftIntro : content?.intro) ?? "");
      setAnnouncement((draft ? content?.draftAnnouncement : content?.announcement) ?? "");
    } catch (err) {
      setGlobalError(errorText(err, "客人端首页内容读取失败"));
    }
  }

  async function publish() {
    if (!projectId.trim() || !intro.trim()) { setGlobalError("请填写综合体项目编号与综合体介绍"); return; }
    setNote("");
    setBusy(true);
    try {
      await api.post(`${base()}/publish`, { intro: intro.trim(), announcement: announcement.trim() });
      setActionResult({ action: "customer_home_content_published", projectId: projectId.trim() });
      void load();
    } catch (err) {
      if (err instanceof ApiError && err.detailCode === "ADMISSION_BLOCKED") {
        setNote("已提交上级审批：审批通过后，请原样再点一次「提交发布」，客人端随即展示。");
        void load(); // 第 430 条 430-R1：重查，写明这次送审的进度与提交时间
      }
      setGlobalError(errorText(err, "客人端首页内容提交失败"));
    } finally {
      setBusy(false);
    }
  }

  // 第十八批 DJ 段第 558 条（第十八批裁决 104 第 3 题、规矩 48「没批的能撤回……审批人那边的单子一并撤掉」；PGM:528 退回起草人、由起草人定）：
  // 待审稿提交人本人撤回送审或放弃待审稿；最高权限撤的是当前待审稿提交人的（控制席判定改动 1）。撤完重查，输入框回到客人现在看到的内容。
  async function withdraw() {
    const pending = published?.draftReviewStatus === "pending_review";
    setNote("");
    setBusy(true);
    try {
      await api.post(`${base()}/draft/withdraw`, {});
      setNote(pending ? "已撤回送审，审批人那边的单子已一并撤掉" : "已放弃待审稿");
      void load();
    } catch (err) {
      setGlobalError(errorText(err, "撤回送审失败"));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="admin-preview" data-testid="customer-home-content">
      <strong>客人端首页：综合体介绍与活动公告（运营编辑后须上级审批，批准才对客人展示）</strong>
      <div className="admin-form-grid" style={{ marginTop: 8 }}>
        <label>项目编号<input aria-label="首页内容项目编号" value={projectId} onChange={(e) => setProjectId(e.target.value)} /></label>
        <button type="button" data-testid="customer-home-content-query" onClick={() => void load()}>查询首页内容</button>
        <span className="admin-muted-action" data-testid="customer-home-content-current">
          {published === undefined ? "未查询" : !published?.publishedAt ? "尚未发布" : `已发布于 ${cnDate(published.publishedAt)}`}
        </span>
        {/* 第 430 条 430-R1（推出项 §1 第 2～4 处；第十八批裁决 100）：写明提交人「姓名（账号）」与送审进度，批准只有提交人原样再交才用得掉；另列线上正文。 */}
        {published?.draftIntro ? <span className="admin-muted-action" data-testid="customer-home-content-draft">
          上次提交待发布的内容已填入下方，提交人 {published.draftSubmittedByName ? `${published.draftSubmittedByName}（${published.draftSubmittedBy}）` : published.draftSubmittedBy}，提交时间 {cnDate(published.draftSubmittedAt)}：{published.draftSubmittedBy === user.id
            ? "获批后原样点「提交发布」即对客人展示；未获批可修改后重新提交"
            : `须由提交人本人获批后原样点「提交发布」才对客人展示；${isMaster ? "你提交即直接发布，替换客人现在看到的内容" : "你修改后提交会另走你自己的审批"}`}
        </span> : null}
        {/* 第十八批 DJ 段推出项速览第 13、15 条（最高权限撤了别人的，申请人那边照样显示「已撤回」；撤回和驳回分开显示）：没有待审稿、最近一次送审已撤回的写明；撤回人只进留痕。 */}
        {published?.draftReviewStatus === "withdrawn" ? <span className="admin-muted-action" data-testid="customer-home-content-withdrawn">
          最近一次送审已撤回：提交人 {published.draftSubmittedByName ? `${published.draftSubmittedByName}（${published.draftSubmittedBy}）` : published.draftSubmittedBy}，提交于 {cnDate(published.draftSubmittedAt)}
        </span> : null}
        {published?.draftIntro && published.draftReviewStatus && REVIEW_PROGRESS[published.draftReviewStatus] ? <span className="admin-muted-action" data-testid="customer-home-content-review">
          送审进度：{REVIEW_PROGRESS[published.draftReviewStatus]}{published.draftReviewStatus === "rejected" ? `，驳回意见：${published.draftReviewComment ?? ""}` : null}
        </span> : null}
        {published?.draftIntro && published.publishedAt ? <div className="admin-muted-action" data-testid="customer-home-content-live">
          <div>客人现在看到的介绍：{published.intro}</div>
          <div>客人现在看到的公告：{published.announcement || "（无）"}</div>
        </div> : null}
        <label>综合体介绍<textarea aria-label="综合体介绍" value={intro} onChange={(e) => setIntro(e.target.value)} /></label>
        <label>活动公告<textarea aria-label="活动公告" value={announcement} onChange={(e) => setAnnouncement(e.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={["customer.home_content.manage"]} disabled={busy}
          data-testid="customer-home-content-publish" onClick={() => void publish()}>{isMaster ? "提交发布（最高权限本人提交即发布）" : "提交发布（须上级审批）"}</PermissionButton>
        {published?.draftIntro && (published.draftSubmittedBy === user.id || isMaster) ? <PermissionButton permissionsState={effectivePermissions}
          permissions={["customer.home_content.manage"]} disabled={busy} data-testid="customer-home-content-withdraw" onClick={() => void withdraw()}>
          {published.draftReviewStatus === "pending_review" ? "撤回送审" : "放弃待审稿"}</PermissionButton> : null}
      </div>
      {note && <p className="admin-muted-action" data-testid="customer-home-content-note">{note}</p>}
    </div>
  );
}
