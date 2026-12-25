// 文件版本：V0.04
// 停车缴费（BSM「出口扫码支付，或在官方 App/小程序提前缴费后在离场宽限时限内离场……不做车牌绑定无感支付」；BSM「无牌车在入口扫码领取临时码、
// 出口凭码缴费」；BSM「连接客人端，客人在官方App/小程序缴费并查看停车抵免券」）：出口码链接（/c/parking?project_id=&code=）经客人链接入口打开本页，
// 按车牌或临时码查费、付款、看离场宽限截止。第 886 条（BSM:1437「停车费只能用停车抵免券抵扣」；规矩 100）：显示本项目券规则与可用张数，可用积分兑换、
// 花钱购买，没用过的购买券可申请退款；默认用系统算好的张数，客人可减张数或不用券，抵到 0 时由客人确认用券离场（记 0 元已缴）。
// 付款只拉起后端签发的小程序微信支付参数（lib/pay.js），拉起参数为空即「支付暂不可用，未扣款」；回来一律查单，渠道确认收款才显示已缴。
// 从首页入口进入（不带项目）时按综合体列表定停车场所在综合体：只有一个就直接用，多个由客人选，客人端已暂停服务的综合体不列；
// 链接带的综合体被关只提示暂停服务（PGM「关闭后菜单不可见或不可点」）。请求带所用综合体（X-Project-Id，后端按综合体拒绝）。
const api = require('../../lib/api')
const core = require('../../core/index')
const pay = require('../../lib/pay')
const { yuan, timeText } = require('../../lib/format')

const PURCHASE_STATUS = { refundable: '', refunding: ' · 退款处理中', refunded: ' · 已退款' }

function vouchersView(view) {
  return Object.assign({}, view, {
    text: `停车抵免券：兑换或购买的每张抵 ${view.creditMinutes} 分钟停车，${view.voucherPointsCost} 积分兑换一张，或 ${yuan(view.voucherPriceCent)} 购买一张；我可用 ${view.availableCount} 张`,
    purchases: view.purchases.map((p) => Object.assign({}, p, {
      text: `${yuan(p.amountCent)} · 抵 ${p.creditMinutes} 分钟 · 付款于 ${timeText(p.paidAt)}${PURCHASE_STATUS[p.status]}`,
    })),
  })
}

/** 停车缴费单、购买单都没有渠道状态，拉起与否只看有没有拉起参数。 */
function launchView(order) {
  return { paymentIntentId: order.id, businessOrderId: order.id, amountCent: order.amountCent, channel: null, gatewayStatus: null,
    paymentUrl: order.paymentUrl || null, launch: order.launch || null }
}

/** 二次确认：点了确定才返回 true。 */
function ask(content, confirmText) {
  return new Promise((resolve) => {
    wx.showModal({ title: '提示', content, confirmText, success: (res) => resolve(res.confirm), fail: () => resolve(false) })
  })
}

/** 获赠券按次抵、只写免费到几点；兑换与购买的券按时长抵（BSM:1437）。 */
function creditText(quote) {
  const minutes = quote.creditMinutes || 0
  if (!quote.freeUntil) return `共 ${minutes} 分钟`
  return `获赠券免费到 ${timeText(quote.freeUntil)}${minutes > 0 ? `，另抵 ${minutes} 分钟` : ''}`
}

function quoteView(quote) {
  const gross = quote.grossFeeCent != null ? quote.grossFeeCent : quote.feeCent
  // 第 1261 条（BSM:1436「提前缴费后在离场宽限时限内离场」）：宽限没到时又多出的费不用付，后端也不收（与 App 同口径）。
  const inGrace = Boolean(quote.graceUntil && new Date(quote.graceUntil) > new Date())
  return Object.assign({}, quote, {
    vehicle: quote.plateNo || `临时码 ${quote.tempCode || '—'}`,
    enteredText: timeText(quote.enteredAt),
    grossText: yuan(gross),
    // 只在实际抵掉小时数大于 0 时显示抵扣一行；金额＝停车费−max(抵后应收, 已缴)（与 App 同口径）。
    offsetText: (quote.creditOffsetHours || 0) > 0 ? `停车抵免券 ${quote.voucherCount} 张（${creditText(quote)}）−${yuan(gross - Math.max(quote.feeCent, quote.paidCent))}` : '',
    paidText: yuan(quote.paidCent),
    dueText: yuan(quote.dueCent),
    payLabel: quote.dueCent > 0 ? '去缴费' : '使用抵免券离场',
    payable: !inGrace && (quote.dueCent > 0 || quote.newVoucherIncluded),
    noPayText: inGrace ? `请在 ${timeText(quote.graceUntil)} 前离场；超过这个时间须补缴。` : '当前无需缴费',
  })
}

Component({
  data: {
    loggedIn: false, paused: false, projectId: '', projects: [], projectNames: [], projectIndex: -1, code: '', vouchers: null, quote: null,
    // asked＝客人上次要用的张数；返回的可能更少（封顶时少一张就一分不少收），再加要从这里往上加。voucherOrder＝购买单的付款状态。
    asked: 0, voucherOrder: null, notice: '', payment: null, paidText: '', busy: false, error: '', unavailable: false, unavailableText: pay.PAYMENT_UNAVAILABLE_TEXT, awaiting: false,
  },
  methods: {
    onLoad(query) {
      this.setData({ projectId: (query && query.project_id) || '', code: (query && query.code) || '' })
    },
    onShow() {
      const loggedIn = api.hasSession()
      const paused = Boolean(this.data.projectId) && !api.projectOpen(this.data.projectId)
      this.setData({ loggedIn, paused })
      if (!loggedIn || paused) return
      if (!this.data.projectId && !this.data.projects.length) {
        api.service('parking').listProjects()
          .then((rows) => {
            const projects = (rows || []).filter((p) => api.projectOpen(p.projectId))
            this.setData({ projects, projectNames: projects.map((p) => p.projectName) })
            if (projects.length === 1) this.useProject(projects[0].projectId)
          })
          .catch((err) => this.setData({ error: err.message || '综合体加载失败' }))
        return
      }
      this.loadVouchers()
    },
    onProject(e) {
      const index = Number(e.detail.value)
      this.setData({ projectIndex: index })
      this.useProject(this.data.projects[index].projectId)
    },
    useProject(projectId) {
      this.setData({ projectId, vouchers: null, voucherOrder: null, quote: null, payment: null, paidText: '' })
      this.loadVouchers()
    },
    parking() {
      return api.service('parking', this.data.projectId)
    },
    // 项目没配齐停车参数时读不到，整块不显示。
    loadVouchers() {
      if (!this.data.projectId) return Promise.resolve()
      return this.parking().getParkingVouchers(this.data.projectId)
        .then((view) => {
          // 换综合体后，上一个综合体晚到的结果不显示，免得换错或买错。
          if (view.projectId === this.data.projectId) this.setData({ vouchers: vouchersView(view) })
        })
        .catch(() => this.setData({ vouchers: null }))
    },
    toLogin() {
      api.toLogin()
    },
    onCode(e) {
      this.setData({ code: e.detail.value })
    },
    async run(action) {
      this.setData({ busy: true, error: '', notice: '' })
      try {
        await action()
      } catch (err) {
        this.setData({ error: err.message || '操作失败，请稍后再试' })
        if (err.detailCode === 'PARKING_VOUCHER_UNAVAILABLE') await this.refresh()
      } finally {
        this.setData({ busy: false })
      }
    },
    lookup() {
      const code = this.data.code.trim()
      if (!code) return
      this.run(async () => {
        this.setData({ payment: null, paidText: '', unavailable: false, awaiting: false })
        await this.query(code)
      })
    },
    async query(code, count) {
      const quote = quoteView(await this.parking().findParkingSession(this.data.projectId, code, count))
      this.setData({ quote, asked: count === undefined ? quote.voucherCount : count })
      if (!this.data.paidText) this.setData({ payment: null, unavailable: false, awaiting: false })
    },
    async requery(count) {
      const quote = this.data.quote
      if (quote) await this.query(quote.plateNo || quote.tempCode, count)
    },
    /** 券有变动或这笔付款不算数之后，张数与停车费都重取；费用取不到就收起旧价。 */
    refresh() {
      return Promise.all([this.loadVouchers(), this.requery().catch(() => this.setData({ quote: null }))])
    },
    lessVoucher() {
      this.run(() => this.requery(this.data.quote.voucherCount - 1))
    },
    moreVoucher() {
      this.run(() => this.requery(this.data.asked + 1))
    },
    // 下单也可能直接返回已缴：旧单其实已付成，服务端当场入账。
    async showPayment(payment) {
      if (payment.status === 'refunding') {
        this.setData({ payment: null, awaiting: false, notice: core.PARKING_PAYMENT_REFUNDING_TEXT })
        await this.refresh()
        return
      }
      this.setData({
        payment,
        awaiting: payment.status === 'pending',
        paidText: payment.status === 'paid' ? `已缴费 ${yuan(payment.amountCent)}，请在 ${timeText(payment.graceUntil)} 前离场；超过这个时间须补缴。` : '',
      })
      if (payment.status === 'paid') await this.loadVouchers()
    },
    pay() {
      this.run(async () => {
        const { parkingSessionId, voucherCount } = this.data.quote
        const payment = await this.parking().createParkingPayment(parkingSessionId, voucherCount)
        await this.showPayment(payment)
        if (payment.status !== 'pending') return
        const result = await pay.launchPayment(launchView(payment))
        if (result === 'unavailable') {
          this.setData({ unavailable: true, awaiting: false })
          return
        }
        await this.showPayment(await this.parking().confirmParkingPayment(payment.id))
      })
    },
    confirm() {
      this.run(async () => this.showPayment(await this.parking().confirmParkingPayment(this.data.payment.id)))
    },
    async redeemVoucher() {
      const { voucherPointsCost, catalogItemId } = this.data.vouchers
      if (!(await ask(`用 ${voucherPointsCost} 积分兑换一张停车抵免券？`, '确认兑换'))) return
      await this.run(async () => {
        await this.parking().redeemPoints(catalogItemId, 1)
        await this.refresh()
      })
    },
    /** 渠道确认收款才有券；没确认的留着「我已完成支付」。 */
    async showVoucherOrder(order) {
      this.setData({ voucherOrder: order.state === 'paid' ? null : order, error: order.error })
      if (order.state === 'paid') await this.refresh()
    },
    async voucherPaid(orderId) {
      return (await this.parking().confirmParkingVoucherOrder(orderId)).status === 'paid'
    },
    buyVoucher() {
      this.run(async () => this.showVoucherOrder(await pay.payAndConfirm(
        async () => launchView(await this.parking().createParkingVoucherOrder(this.data.projectId)), (id) => this.voucherPaid(id))))
    },
    confirmVoucherOrder() {
      this.run(async () => this.showVoucherOrder(await pay.recheck(this.data.voucherOrder.intentId, (id) => this.voucherPaid(id))))
    },
    async refundVoucher(e) {
      const purchase = this.data.vouchers.purchases.find((p) => p.orderId === e.currentTarget.dataset.id)
      if (!(await ask(`退款后这张券马上作废，${yuan(purchase.amountCent)} 由财务核实后按原付款方式退回`, '确认退款'))) return
      await this.run(async () => {
        // 退不成（券已用掉等）也重取，列表照实显示。
        try {
          await this.parking().refundParkingVoucherOrder(purchase.orderId)
        } finally {
          await this.refresh()
        }
      })
    },
  },
})
