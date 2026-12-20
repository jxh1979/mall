package com.complex.terminal

// 文件版本：V0.02

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * 第十八批 DH 段第 395 条 EC-R6（PGM:287「界面全中文（所有终端零英文）」）：员工端工资条提成明细的来源名与追溯扣回待处理。
 * 卡座提成追溯行按台账说明分「追溯冲回」与「追溯调整」，别的来源照旧；追溯扣回待处理只打文字、不打台账编号。
 */
class PayrollPresentationTest {
  @Test
  fun commissionSourceLabelNamesRetroRowsByNote() {
    assertEquals("卡座提成追溯冲回", commissionSourceLabel("settlement_retro", "卡座提成追溯冲回（账单 BB-1，营业日 2026 年 10 月 2 日）"))
    assertEquals("卡座提成追溯调整", commissionSourceLabel("settlement_retro", "卡座提成追溯追收（账单 BB-1，营业日 2026 年 10 月 2 日）"))
    assertEquals("服务点单份额", commissionSourceLabel("service_order", "卡座提成追溯冲回"))
    assertEquals("其他", commissionSourceLabel(null, null))
  }

  @Test
  fun retroRecoveryPendingShowsMessageWithoutLedgerId() {
    val detail = PayrollStatementDetail(
      statement = PayrollStatementRow(id = "pay-1", month = "2099-10", baseCent = 500000, taxCent = 0, totalCent = 400000),
      status = "closed", statementKind = "monthly", schemeVersionId = "scheme-1", factsId = "facts-1",
      paymentDueDate = "2099-11-05", arApItemId = "ap-1", paidAmountCent = 0,
      lines = listOf(PayrollLine("base", "base", "base", "基础工资", 500000, 0, 0, 500000, "scheme", "scheme-1")),
      worktime = null, corrections = emptyList(), payments = emptyList(),
      pendingItems = listOf(
        PayrollPendingItem("RETRO_RECOVERY_PENDING", "scr_x1", "卡座提成追溯扣回还剩 2,000.00 元，下个月工资接着扣"),
        PayrollPendingItem("OTHER_PENDING", "src_y1", "排班未确认"),
      ),
    )
    val text = payrollDetailText(detail)
    assertContains(text, "待处理：卡座提成追溯扣回还剩 2,000.00 元，下个月工资接着扣\n")
    assertFalse(text.contains("scr_x1"))
    assertContains(text, "待处理：排班未确认（src_y1）")
    val parser = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    val tagged = detail.copy(
      lines = listOf(parser.decodeFromString<PayrollLine>("""{"id":"l","componentCode":"commission","componentType":"commission","description":"酒吧提成","grossCent":100,"embeddedLeaveCent":0,"additionalLeaveCent":0,"amountCent":100,"sourceType":"bar_commission","sourceId":"calc_1","sourceLabel":"甲店 · 账单甲 · 15%"}""")),
      pendingItems = listOf(parser.decodeFromString<PayrollPendingItem>("""{"code":"BAR_COMMISSION_PENDING","sourceId":"pending_1","message":"待核实","sourceLabel":"甲店 · 账单乙"}""")),
    )
    val labels = payrollDetailText(tagged)
    assertContains(labels, "来源：甲店 · 账单甲 · 15%")
    assertContains(labels, "待核实（甲店 · 账单乙）")
    assertFalse(labels.contains("calc_1") || labels.contains("pending_1"))
  }
}
