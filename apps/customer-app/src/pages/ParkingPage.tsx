// 文件版本：V0.05
import { Alert, Button, Card, Descriptions, Input, List, Popconfirm, Select, Space, Typography } from "antd";
import { useEffect, useState } from "react";

import { ApiError, PARKING_PAYMENT_REFUNDING_TEXT, PAYMENT_UNAVAILABLE_TEXT, launchDecision } from "@complex/customer-core";
import type { CustomerProject, CustomerService, ParkingPayment, ParkingSessionQuote, ParkingVoucherOrder, ParkingVouchers } from "@complex/customer-core";

import { CUSTOMER_PAY_HOSTS } from "../api";
import { platform } from "../platform";

const { Paragraph } = Typography;

function yuan(cent: number): string {
  return `¥${(cent / 100).toFixed(2)}`;
}

function localTime(iso: string | null | undefined): string {
  return iso ? new Date(iso).toLocaleString("zh-CN", { hour12: false }) : "-";
}

/** 获赠券按次抵、只写免费到几点；兑换与购买的券按时长抵（BSM:1437）。 */
function creditText(quote: ParkingSessionQuote): string {
  const minutes = quote.creditMinutes ?? 0;
  if (!quote.freeUntil) return `共 ${minutes} 分钟`;
  return `获赠券免费到 ${localTime(quote.freeUntil)}${minutes > 0 ? `，另抵 ${minutes} 分钟` : ""}`;
}

// HP-P01（BSM L1435「出口扫码支付，或在官方 App/小程序提前缴费后在离场宽限时限内离场……不做车牌绑定无感支付」；
// L1433「无牌车在入口扫码领取临时码、出口凭码缴费」）：出口二维码与 App 内入口都打开本页，按车牌或临时码查、付款、看离场宽限截止。
// 第 886 条（BSM:1437「停车费只能用停车抵免券抵扣」；BSM:1448「缴费并查看停车抵免券」；规矩 100）：显示本项目券规则与可用张数，可用积分兑换、
// 花钱购买，没用过的购买券可申请退款；默认用系统算好的张数，客人可减张数或不用券，抵到 0 时由客人确认用券离场（记 0 元已缴）。
// 在线付款按 launchDecision：支付渠道未配置（拉起参数为空）或本端拉不起的方式显示「支付暂不可用，未扣款」，不给「我已完成支付」；
// H5 付款页交系统打开（客人包不在应用内加载远程网页），付完点「我已完成支付」查单，渠道确认收款才记已缴。
// 从首页入口进入（不带项目）时按综合体列表定停车场所在综合体：只有一个就直接用，多个由客人选；客人端已暂停服务的综合体不列
// （PGM「关闭后菜单不可见或不可点」）。所用综合体报给外壳（请求带 X-Project-Id，后端按综合体拒绝）。
const PURCHASE_STATUS = { refundable: "", refunding: " · 退款处理中", refunded: " · 已退款" };

/** 一笔在线付款（停车缴费、购买停车抵免券共用）：有拉起参数才给「前往支付」与「我已完成支付」。 */
function PaySteps({ order, busy, run, onConfirm, unavailableTestId }: { order: ParkingPayment | ParkingVoucherOrder; busy: boolean;
  run: (action: () => Promise<void>) => Promise<void>; onConfirm: () => void; unavailableTestId: string }): React.ReactElement {
  const decision = launchDecision({ paymentIntentId: order.id, businessOrderId: order.id, amountCent: order.amountCent,
    channel: null, gatewayStatus: null, paymentUrl: order.paymentUrl ?? null, launch: order.launch ?? null }, "app", CUSTOMER_PAY_HOSTS);
  if (decision.action !== "open_url") {
    return <Alert type="warning" showIcon data-testid={unavailableTestId} message={PAYMENT_UNAVAILABLE_TEXT} style={{ marginTop: 12 }} />;
  }
  const openPayment = () => run(async () => {
    if (!(await platform.openPayment(decision.url))) throw new Error(PAYMENT_UNAVAILABLE_TEXT);
  });
  return (
    <Space direction="vertical" style={{ marginTop: 12 }}>
      <Button type="primary" onClick={openPayment} disabled={busy}>前往支付 {yuan(order.amountCent)}</Button>
      <Button onClick={onConfirm} disabled={busy}>我已完成支付</Button>
    </Space>
  );
}

export function ParkingPage({ service, initialProjectId, initialCode, projectOpen = () => true, onProject }: { service: CustomerService;
  initialProjectId?: string; initialCode?: string; projectOpen?: (projectId: string) => boolean;
  onProject?: (projectId: string) => void }): React.ReactElement {
  const [projectId, setProjectId] = useState(initialProjectId ?? "");
  const [projects, setProjects] = useState<CustomerProject[] | null>(null);
  const [code, setCode] = useState(initialCode ?? "");
  const [quote, setQuote] = useState<ParkingSessionQuote | null>(null);
  const [payment, setPayment] = useState<ParkingPayment | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const [vouchers, setVouchers] = useState<ParkingVouchers | null>(null);
  const [voucherOrder, setVoucherOrder] = useState<ParkingVoucherOrder | null>(null);
  // 客人上次要用的张数；返回的张数可能更少（封顶时少一张就一分不少收），再加要从这里往上加。
  const [asked, setAsked] = useState(0);

  const choose = (id: string) => {
    setProjectId(id);
    setQuote(null);
    setPayment(null);
    setVoucherOrder(null);
    onProject?.(id);
  };

  useEffect(() => {
    if (initialProjectId) return;
    service.listProjects()
      .then((rows) => {
        const open = (rows ?? []).filter((row) => projectOpen(row.projectId));
        setProjects(open);
        if (open.length === 1) choose(open[0]!.projectId);
      })
      .catch((err) => {
        setProjects([]);
        setError(err instanceof Error ? err.message : "综合体加载失败");
      });
    // 只在进入本页时定一次综合体。
  }, [service, initialProjectId]);

  // 项目没配齐停车参数时读不到，整块不显示。
  const loadVouchers = () => service.getParkingVouchers(projectId).then(setVouchers).catch(() => setVouchers(null));
  useEffect(() => {
    if (projectId) void loadVouchers();
  }, [service, projectId]);

  async function query(target: string, count?: number) {
    const next = await service.findParkingSession(projectId, target, count);
    setPayment((current) => (current?.status === "paid" ? current : null));
    setQuote(next);
    setAsked(count ?? next.voucherCount);
  }
  const requery = async (count?: number) => {
    if (quote) await query(quote.plateNo ?? quote.tempCode ?? code.trim(), count);
  };
  /** 券有变动或这笔付款不算数之后，张数与停车费都重取；费用取不到就收起旧价。 */
  const refresh = () => Promise.all([loadVouchers(), requery().catch(() => setQuote(null))]);

  async function run(action: () => Promise<void>) {
    setBusy(true);
    setError(null);
    setNotice(null);
    try {
      await action();
    } catch (err) {
      setError(err instanceof Error ? err.message : "操作失败，请稍后再试");
      if (err instanceof ApiError && err.detailCode === "PARKING_VOUCHER_UNAVAILABLE") await refresh();
    } finally {
      setBusy(false);
    }
  }

  const lookup = () => run(async () => {
    setPayment(null);
    await query(code.trim());
  });
  // 下单也可能直接返回已缴：旧单其实已付成，服务端当场入账。
  const settled = async (next: ParkingPayment) => {
    setPayment(next.status === "refunding" ? null : next);
    if (next.status === "refunding") {
      setNotice(PARKING_PAYMENT_REFUNDING_TEXT);
      await refresh();
    } else if (next.status === "paid") {
      await loadVouchers();
    }
  };
  const pay = () => run(async () => {
    if (quote) await settled(await service.createParkingPayment(quote.parkingSessionId, quote.voucherCount));
  });
  const confirm = () => run(async () => {
    if (payment) await settled(await service.confirmParkingPayment(payment.id));
  });
  const redeemVoucher = (catalogItemId: string) => run(async () => {
    await service.redeemPoints(catalogItemId, 1);
    await refresh();
  });
  const buyVoucher = () => run(async () => setVoucherOrder(await service.createParkingVoucherOrder(projectId)));
  const confirmVoucherOrder = (orderId: string) => run(async () => {
    await service.confirmParkingVoucherOrder(orderId);
    setVoucherOrder(null);
    await refresh();
  });
  // 退不成（券已用掉等）也重取，列表照实显示。
  const refundVoucher = (orderId: string) => run(async () => {
    try {
      await service.refundParkingVoucherOrder(orderId);
    } finally {
      await refresh();
    }
  });
  const inGrace = Boolean(quote?.graceUntil && new Date(quote.graceUntil) > new Date());
  // 第 1261 条（BSM:1436「提前缴费后在离场宽限时限内离场」）：宽限没到时又多出的费不用付，后端也不收。
  const payable = Boolean(quote && !inGrace && (quote.dueCent > 0 || quote.newVoucherIncluded));

  return (
    <Card title="停车缴费" data-testid="parking-page">
      {projects && projects.length > 1 ? (
        <Select aria-label="停车场所在综合体" placeholder="请选择停车场所在综合体" value={projectId || undefined} onChange={choose}
          style={{ width: "100%", marginBottom: 12 }} options={projects.map((item) => ({ value: item.projectId, label: item.projectName }))} />
      ) : null}
      {!projectId && projects?.length === 0 ? <Alert type="warning" showIcon message="请扫描停车场出口二维码或从停车场入口进入本页" /> : null}
      <Space.Compact style={{ width: "100%", marginBottom: 12 }}>
        <Input aria-label="车牌号或临时码" placeholder="车牌号或临时码" value={code} onChange={(e) => setCode(e.target.value)} />
        <Button type="primary" onClick={lookup} disabled={busy || !projectId || !code.trim()}>查询停车费</Button>
      </Space.Compact>
      {/* 换综合体后，上一个综合体晚到的结果不显示，免得换错或买错。 */}
      {vouchers?.projectId === projectId ? (
        <div data-testid="parking-vouchers" style={{ marginBottom: 12 }}>
          <Paragraph style={{ marginBottom: 8 }}>
            停车抵免券：兑换或购买的每张抵 {vouchers.creditMinutes} 分钟停车，{vouchers.voucherPointsCost} 积分兑换一张，或 {yuan(vouchers.voucherPriceCent)} 购买一张；我可用 {vouchers.availableCount} 张
          </Paragraph>
          <Space>
            <Popconfirm title={`用 ${vouchers.voucherPointsCost} 积分兑换一张停车抵免券？`} okText="确认兑换" cancelText="取消"
              onConfirm={() => void redeemVoucher(vouchers.catalogItemId)}>
              <Button size="small" disabled={busy} data-testid="parking-voucher-redeem">用积分兑换</Button>
            </Popconfirm>
            <Button size="small" disabled={busy} data-testid="parking-voucher-buy" onClick={buyVoucher}>购买</Button>
          </Space>
          {voucherOrder ? <PaySteps order={voucherOrder} busy={busy} run={run} onConfirm={() => void confirmVoucherOrder(voucherOrder.id)}
            unavailableTestId="parking-voucher-payment-unavailable" /> : null}
          {vouchers.purchases.length ? (
            <List size="small" header="我买的停车抵免券" dataSource={vouchers.purchases} renderItem={(item) => (
              <List.Item key={item.orderId} data-testid={`parking-voucher-purchase-${item.orderId}`} actions={item.status === "refundable" ? [
                <Popconfirm key="refund" title={`退款后这张券马上作废，${yuan(item.amountCent)} 由财务核实后按原付款方式退回`} okText="确认退款" cancelText="取消"
                  onConfirm={() => void refundVoucher(item.orderId)}>
                  <Button size="small" disabled={busy} data-testid={`parking-voucher-refund-${item.orderId}`}>退款</Button>
                </Popconfirm>] : undefined}>
                {yuan(item.amountCent)} · 抵 {item.creditMinutes} 分钟 · 付款于 {localTime(item.paidAt)}{PURCHASE_STATUS[item.status]}
              </List.Item>
            )} />
          ) : null}
        </div>
      ) : null}
      {notice ? <Alert type="info" showIcon message={notice} style={{ marginBottom: 12 }} /> : null}
      {error ? <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} /> : null}
      {quote ? (
        <Descriptions column={1} size="small" bordered>
          <Descriptions.Item label="车辆">{quote.plateNo ?? `临时码 ${quote.tempCode ?? "-"}`}</Descriptions.Item>
          <Descriptions.Item label="入场时间">{localTime(quote.enteredAt)}</Descriptions.Item>
          <Descriptions.Item label="停车费">{yuan(quote.grossFeeCent ?? quote.feeCent)}</Descriptions.Item>
          <Descriptions.Item label="使用停车抵免券">
            <Space>
              <Button size="small" aria-label="少用一张停车抵免券" disabled={busy || payment?.status === "paid" || quote.voucherCount <= 0}
                onClick={() => void run(() => requery(quote.voucherCount - 1))}>−</Button>
              <span data-testid="parking-voucher-count">{quote.voucherCount} 张（可用 {quote.voucherAvailableCount} 张）</span>
              <Button size="small" aria-label="多用一张停车抵免券" disabled={busy || payment?.status === "paid" || asked >= quote.voucherAvailableCount}
                onClick={() => void run(() => requery(asked + 1))}>+</Button>
            </Space>
          </Descriptions.Item>
          {/* 台账旧条第 11 条「一分没少收＝没用掉抵免」：只在实际抵掉小时数大于 0 时显示抵扣一行；
              金额按实际少收＝停车费−max(抵后应收, 已缴)，与后端折回小时数同口径。 */}
          {(quote.creditOffsetHours ?? 0) > 0 ? (
            <Descriptions.Item label={`停车抵免券 ${quote.voucherCount} 张（${creditText(quote)}）`}>
              <span data-testid="parking-credit-offset">−{yuan((quote.grossFeeCent ?? quote.feeCent) - Math.max(quote.feeCent, quote.paidCent))}</span>
            </Descriptions.Item>
          ) : null}
          <Descriptions.Item label="已缴">{yuan(quote.paidCent)}</Descriptions.Item>
          <Descriptions.Item label="应缴"><span data-testid="parking-due">{yuan(quote.dueCent)}</span></Descriptions.Item>
        </Descriptions>
      ) : null}
      {quote && payable && !payment ? (
        <Button type="primary" style={{ marginTop: 12 }} onClick={pay} disabled={busy}>{quote.dueCent > 0 ? "去缴费" : "使用抵免券离场"}</Button>
      ) : null}
      {quote && !payable && !payment ? (
        <Paragraph style={{ marginTop: 12 }}>
          {inGrace ? `请在 ${localTime(quote.graceUntil)} 前离场；超过这个时间须补缴。` : "当前无需缴费"}
        </Paragraph>
      ) : null}
      {payment?.status === "pending" ? <PaySteps order={payment} busy={busy} run={run} onConfirm={confirm} unavailableTestId="parking-payment-unavailable" /> : null}
      {payment && payment.status === "paid" ? (
        <Paragraph data-testid="parking-grace" style={{ marginTop: 12 }}>
          已缴费 {yuan(payment.amountCent)}，请在 {localTime(payment.graceUntil)} 前离场；超过这个时间须补缴。
        </Paragraph>
      ) : null}
    </Card>
  );
}
