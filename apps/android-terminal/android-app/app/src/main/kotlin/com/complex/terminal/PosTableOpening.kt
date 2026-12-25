package com.complex.terminal

// 文件版本：V0.02

import android.text.InputType
import android.widget.LinearLayout

/**
 * 第十八批 EI 段 739-R5（BSM:1065 有最低消费的台位开台与首单一起提交；BSM:1059「到店开台」）：平板开台前填人数；台位已预留的写明是为该订台客人开台，
 * 确认后自动带上订台号，取消则什么都不提交。第十八批 GK 段 1216-R2（BSM:1021）：没订台的可填客人手机号，按当天已核销的门票记客人来源；
 * 本台上一次开台没拿到结果的，照上次填的预填，原样再提交才认得出是同一次（PGM:303）。
 */
internal fun MainActivity.askPosOpening(table: BarTableAvailabilityRow, onConfirm: (guestCount: Int, customerPhone: String?) -> Unit) {
  val last = (workflow.operationKeys.unconfirmed("bar-table-open") as? BarTableOpenRequest)?.takeIf { it.tableId == table.id }
  val guests = editText("人数").apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(last?.guestCount?.toString()) }
  val phone = editText("客人手机号（选填，按当天已核销的门票记客人来源）").apply { inputType = InputType.TYPE_CLASS_PHONE; setText(last?.customerPhone) }
  val form = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL; addView(guests); if (table.heldReservationId == null) addView(phone)
  }
  android.app.AlertDialog.Builder(this)
    .setTitle(if (table.heldReservationId != null) "为该订台客人开台" else "开台")
    .setMessage((if (table.heldReservationId != null) "该台位已预留（订台号 ${table.heldReservationId}），确认到店的就是这位客人。\n" else "") + "填写人数后开台，并提交购物车里的首单。")
    .setView(form)
    .setPositiveButton("开台并下单") { _, _ ->
      val count = guests.text.toString().trim().toIntOrNull() ?: 0
      if (count > 0) onConfirm(count, phone.text.toString().trim().ifEmpty { null }) else android.widget.Toast.makeText(this, "请填写人数", android.widget.Toast.LENGTH_SHORT).show()
    }
    .setNegativeButton("取消", null)
    .show()
}
