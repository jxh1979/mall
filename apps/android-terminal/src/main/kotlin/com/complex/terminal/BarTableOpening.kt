package com.complex.terminal

// 文件版本：V0.02

import kotlinx.serialization.Serializable

/**
 * 开台并提交首单 POST /api/v1/bar/table-sessions：items 同下单，reservationId 为该台位占台的订台号（没有不带）。
 * customerPhone 只在没订台时填：后端按这位客人当天已核销的门票从哪买的记客人来源（第十八批 GK 段 1216-R2，BSM:1021）。
 */
@Serializable
data class BarTableOpenRequest(
  val idempotencyKey: String,
  val barId: String,
  val tableId: String,
  val reservationId: String? = null,
  val guestCount: Int,
  val items: List<Map<String, String>>,
  val customerPhone: String? = null,
)

/** 开台响应里终端要用的两项：会话编号、随本次开台提交的首单编号。 */
@Serializable
data class BarTableOpenRecord(val id: String = "", val firstOrderId: String = "")

/**
 * 第十八批 EI 段 739-R5（BSM:1065「有最低消费的台位，所选可计入最低消费的商品金额达到该台位适用的最低消费，才能确认开台并提交首单」；
 * BSM:1081 吧台直点「不占用台位，也不参与最低消费」）：平板点单选的台位是否要走「开台并提交首单」——空闲、有最低消费、不是吧台位；其余照旧直接下单。
 */
fun opensWithFirstOrder(table: BarTableAvailabilityRow?): Boolean =
  table?.status == "active" && (table.minConsumptionCent ?: 0) > 0 && table.tableType != "bar_counter"

/** 739-R5：首单还没达到本台最低消费时的提示（元，两位小数）；不用走开台或已选够为空。金额以后端成单为准。 */
fun barFirstOrderGapText(table: BarTableAvailabilityRow?, pickedCent: Long): String? {
  val minimum = table?.minConsumptionCent ?: 0
  if (!opensWithFirstOrder(table) || pickedCent >= minimum) return null
  return "本台最低消费 ¥${"%.2f".format(minimum / 100.0)}，还差 ¥${"%.2f".format((minimum - pickedCent) / 100.0)}，选够才能开台"
}

/**
 * 739-R5（BSM:1059「到店开台」；PGM:303「同一个操作被重复提交，系统只认一次」）：平板开台并提交首单，已预留的台位自动带上占台的订台号；
 * 请求编号从登记表 [keys] 取（槽 bar-table-open，内容＝去掉编号的请求），没拿到结果再提交沿用原编号。返回首单，接按桌结账。
 */
fun TerminalApiClient.openBarTableWithFirstOrder(barId: String, table: BarTableAvailabilityRow, guestCount: Int, items: List<Map<String, String>>,
  keys: TerminalOperationKeys, customerPhone: String? = null): BarOrderRecord {
  val content = BarTableOpenRequest(idempotencyKey = "", barId = barId, tableId = requireNotNull(table.id), reservationId = table.heldReservationId,
    guestCount = guestCount, items = items, customerPhone = customerPhone)
  val opened = keys.submit("bar-table-open", content, "bar-table-open") { key -> openBarTable(content.copy(idempotencyKey = key)) to lastReplayedNotice.get() }
  return BarOrderRecord(id = opened.firstOrderId, tableId = table.id)
}
