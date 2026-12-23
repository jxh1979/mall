package com.complex.terminal

// 文件版本：V0.01

import android.text.InputType

/**
 * 第十八批 EI 段 739-R5（BSM:1065 有最低消费的台位开台与首单一起提交；BSM:1059「到店开台」）：平板开台前填人数；台位已预留的写明是为该订台客人开台，
 * 确认后自动带上订台号，取消则什么都不提交。
 */
internal fun MainActivity.askPosOpening(table: BarTableAvailabilityRow, onConfirm: (guestCount: Int) -> Unit) {
  val guests = editText("人数").apply { inputType = InputType.TYPE_CLASS_NUMBER }
  android.app.AlertDialog.Builder(this)
    .setTitle(if (table.heldReservationId != null) "为该订台客人开台" else "开台")
    .setMessage((if (table.heldReservationId != null) "该台位已预留（订台号 ${table.heldReservationId}），确认到店的就是这位客人。\n" else "") + "填写人数后开台，并提交购物车里的首单。")
    .setView(guests)
    .setPositiveButton("开台并下单") { _, _ ->
      val count = guests.text.toString().trim().toIntOrNull() ?: 0
      if (count > 0) onConfirm(count) else android.widget.Toast.makeText(this, "请填写人数", android.widget.Toast.LENGTH_SHORT).show()
    }
    .setNegativeButton("取消", null)
    .show()
}
