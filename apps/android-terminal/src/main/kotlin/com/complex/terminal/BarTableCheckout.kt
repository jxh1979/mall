package com.complex.terminal

// 文件版本：V0.01

import java.time.Instant

/**
 * 第 1338 条 1338-R1（BSM:959「按这一桌整单结账」）：本桌这次开台还没结清的账单，按下单先后；并台的列全组（BSM:1059），关台也是整组一起关。
 * 给了 [orderId] 只取那一单（吧台位用，BSM:1081「吧台直点每笔为一张独立账单」）。订单与开台会话取网页后台同一份列表；没开账单的单先开出来，
 * 合计才是要收的数。已确认坏账的单不算（BSM:1110，与关台闸同口径）；有争议（异常）又没付清的照列，只是不收（[collectible]）。
 * shortcut: 拉全部订单在端上按桌筛，订单量大了改成服务端按桌查；转台后原桌的单不在新桌列出（关台时服务端仍会拦），要列须订单列表带开台会话号。
 */
fun TerminalWorkflow.unpaidTableBills(tableId: String, orderId: String? = null): List<BarBillRecord> {
  val openedAt = if (orderId == null) groupOpenedAt(tableId) else emptyMap()
  return api.listBarOrders()
    .filter { it.status != "cancelled" && it.suspensionStatus !in setOf("bad_debt_processing", "written_off_closed") }
    .map { order -> (order.createdAt?.let(Instant::parse) ?: Instant.MAX) to order }
    .filter { (at, order) -> if (orderId != null) order.id == orderId else openedAt[order.tableId]?.let { at >= it } == true }
    .sortedBy { (at, _) -> at }
    .flatMap { (_, order) ->
      if (order.bills.isEmpty()) listOfNotNull(order.takeIf { it.totalAmountCent > 0 }?.let { createBarOrderBill(it.id) })
      else order.bills.filter { it.status in setOf("unpaid", "partial_paid", "abnormal") }.map {
        BarBillRecord(id = it.id, billNo = it.billNo, orderId = order.id, payableAmountCent = it.payableAmountCent, paidAmountCent = it.paidAmountCent,
          tipAmountCent = it.tipAmountCent, paymentStatus = it.status)
      }.filter { it.collectible || it.remainingDueCent > 0 }
    }
}

/** 本桌所在台组的各张台与各自这次开台的时刻；没开台的只有本桌、不限时刻。关台后被并的会话仍是 merged，先取每张台最近一次开台再认台组，不把以前的台组带进来。 */
private fun TerminalWorkflow.groupOpenedAt(tableId: String): Map<String?, Instant> {
  val sessions = api.listBarTableSessions()
  val latest = sessions.filter { it.status in setOf("open", "merged") && it.openedAt != null }
    .groupBy { it.tableId }.mapValues { (_, rows) -> rows.maxBy { Instant.parse(it.openedAt) } }
  fun root(session: BarTableSessionRow) = generateSequence(session) { child -> sessions.firstOrNull { it.id == child.sourceSessionId } }.last().id
  val mine = latest[tableId] ?: return mapOf(tableId to Instant.MIN)
  return latest.filterValues { root(it) == root(mine) }.mapValues { (_, session) -> Instant.parse(session.openedAt) }
}

/** 账单异常期间等主管处置（ENUM:221），服务端不收款。 */
val BarBillRecord.collectible: Boolean get() = paymentStatus != "abnormal"

/** 1338-R1「整桌结算」：能收的逐张扫码结账，哪一张没结成就停下抛出；是否都结清由界面重新列一遍本桌的单来定，不凭这里没报错就说已结清。 */
fun TerminalWorkflow.settleWholeTable(bills: List<BarBillRecord>, channel: String, memberPhone: String? = null) =
  bills.filter { it.collectible }.forEach { settleBarBillByScan(it, channel, memberPhone) }

/** 1338-R1：结账屏的本桌未结清单与能收的合计；已开台的桌一张不剩才说可以关台。桌台写名称、账单写账单号（第 1344 条 1344-R1）。 */
fun tableCheckoutText(tableName: String, bills: List<BarBillRecord>, opened: Boolean = true): String =
  if (bills.isEmpty()) "$tableName · " + if (opened) "本桌已全部结清，可以关台" else "没有未结清的单"
  else "$tableName · 未结清 ${bills.size} 张，合计 ¥${fen(bills.filter { it.collectible }.sumOf { it.remainingDueCent })}" +
    bills.joinToString("") { "\n" + tableBillText(it) }

fun tableBillText(bill: BarBillRecord): String =
  "账单 ${shownName(bill.billNo)}　¥${fen(bill.remainingDueCent)}" + if (bill.collectible) "" else "（异常，等主管处置，现在不能收款）"

private fun fen(cents: Long): String = "%.2f".format(cents / 100.0)
