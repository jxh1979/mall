package com.complex.terminal

// 文件版本：V0.01

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * 第 1338 条 1338-R1（BSM:959「按这一桌整单结账」）：选中有人的桌先列本次开台没结清的单和合计，「整桌结算」逐张结清；
 * 离开再进只剩没收的，哪一张没结清都不算结清。假后端按结算请求改账单状态，中途可指定某张结算失败、某张有争议、把 t3 并进 t1。
 */
class BarTableCheckoutTest {
  private class Backend(var failOn: String? = null, val disputed: String? = null, val joined: Boolean = false) {
    /** 账单号 → 应付（分）；结清的移进 [paid]。 */
    val due = linkedMapOf("bill_1" to 8_000L, "bill_2" to 5_000L, "bill_4" to 6_000L, "bill_5" to 8_000L, "bill_6" to 5_000L)
    val paid = mutableSetOf<String>()
    val billed = mutableListOf<String>()

    private fun bill(id: String) =
      """{"id":"$id","bill_no":"BB-$id","status":"${if (id in paid) "paid" else if (id == disputed) "abnormal" else "unpaid"}","payable_amount_cent":${due[id]},"paid_amount_cent":${if (id in paid) due[id] else 0},"tip_amount_cent":0}"""

    private fun order(id: String, table: String, at: String, bills: String, status: String = "submitted", suspension: String? = null, amount: Long = 100) =
      """{"id":"$id","table_id":"$table","status":"$status","total_amount_cent":$amount,"created_at":"$at","bills":[$bills]${suspension?.let { ",\"suspension_status\":\"$it\"" } ?: ""}}"""

    fun answer(method: String, path: String): Pair<Int, String> {
      val settling = Regex("/bar/bills/([^/]+)/settle").find(path)?.groupValues?.get(1)
      return when {
        method == "GET" && path == "/api/v1/bar/table-sessions" -> 200 to """{"items":[
          {"id":"s_old","table_id":"t1","status":"closed","opened_at":"2026-12-24T12:00:00Z"},
          {"id":"s_stale","table_id":"t2","status":"merged","opened_at":"2026-12-24T12:10:00Z","source_session_id":"s_old"},
          ${if (joined) """{"id":"s_joined","table_id":"t3","status":"merged","opened_at":"2026-12-25T12:20:00Z","source_session_id":"s_now"},""" else ""}
          {"id":"s_now","table_id":"t1","status":"open","opened_at":"2026-12-25T12:00:00Z"}]}"""
        method == "GET" && path == "/api/v1/bar/orders" -> 200 to """{"items":[
          ${order("o_unbilled", "t1", "2026-12-25T14:00:00Z", if ("o_unbilled" in billed) bill("bill_3") else "").takeIf { "bill_3" in due } ?: order("o_free", "t1", "2026-12-25T14:00:00Z", "", amount = 0)},
          ${order("o_2", "t1", "2026-12-25T13:00:00Z", bill("bill_2"))},
          ${order("o_1", "t1", "2026-12-25T12:00:00Z", bill("bill_1"))},
          ${order("o_bad", "t1", "2026-12-25T12:30:00Z", UNPAID, suspension = "bad_debt_processing")},
          ${order("o_cancelled", "t1", "2026-12-25T12:30:00Z", "", status = "cancelled")},
          ${order("o_merged", "t1", "2026-12-25T12:30:00Z", UNPAID.replace("unpaid", "merged"))},
          ${order("o_before", "t1", "2026-12-24T13:00:00Z", UNPAID)},
          ${order("o_paid_disputed", "t1", "2026-12-25T12:30:00Z", UNPAID.replace("unpaid", "abnormal").replace("\"paid_amount_cent\":0", "\"paid_amount_cent\":999"))},
          ${order("o_4", "t3", "2026-12-25T12:40:00Z", bill("bill_4"))},
          ${order("o_5", "counter", "2026-12-25T12:00:00Z", bill("bill_5"))},
          ${order("o_6", "counter", "2026-12-25T12:01:00Z", bill("bill_6"))},
          ${order("o_other", "t2", "2026-12-25T13:00:00Z", UNPAID)}]}"""
        path == "/api/v1/bar/orders/o_unbilled/bill" -> { billed += "o_unbilled"; 200 to """{"id":"bill_3","bill_no":"BB-bill_3","payable_amount_cent":${due["bill_3"]}}""" }
        path.endsWith("/pay-intents") -> 200 to """{"id":"pi_1","status":"created"}"""
        settling != null && settling == failOn -> 409 to """{"code":"CONFLICT","message":"客人还没付款"}"""
        settling != null -> { paid += settling; 200 to """{"id":"$settling","payment_status":"paid","settlement_status":"settled"}""" }
        else -> 404 to """{"message":"$method $path"}"""
      }
    }

    private companion object {
      const val UNPAID = """{"id":"bill_x","bill_no":"BB-X","status":"unpaid","payable_amount_cent":999,"paid_amount_cent":0,"tip_amount_cent":0}"""
    }
  }

  private fun withTable(backend: Backend, block: (TerminalWorkflow) -> Unit) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
      exchange.requestBody.readBytes()
      val (status, data) = backend.answer(exchange.requestMethod, exchange.requestURI.path)
      val bytes = (if (status == 200) """{"code":"OK","data":$data}""" else data).toByteArray(Charsets.UTF_8)
      exchange.sendResponseHeaders(status, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      block(TerminalWorkflow(TerminalApiClient("http://127.0.0.1:${server.address.port}").apply { accessToken = "tok"; terminalType = "tablet" }, InMemoryLocalStore()))
    } finally { server.stop(0) }
  }

  private fun due(bills: List<BarBillRecord>) = bills.map { it.id to it.remainingDueCent }

  @Test
  fun wholeTableAddsUpEveryUnpaidBillOfThisSitting() = withTable(Backend()) { workflow ->
    val bills = workflow.unpaidTableBills("t1")

    assertEquals(listOf("bill_1" to 8_000L, "bill_2" to 5_000L), due(bills))
    assertEquals("卡座一 · 未结清 2 张，合计 ¥130.00\n账单 BB-bill_1　¥80.00\n账单 BB-bill_2　¥50.00", tableCheckoutText("卡座一", bills))

    workflow.settleWholeTable(bills, "wechat")
    val left = workflow.unpaidTableBills("t1")
    assertEquals(emptyList(), left)
    assertEquals("卡座一 · 本桌已全部结清，可以关台", tableCheckoutText("卡座一", left))
    assertEquals("吧台 · 没有未结清的单", tableCheckoutText("吧台", left, opened = false))
  }

  @Test
  fun aBillThatFailsStaysListedAndTheRestIsNotShownAsSettled() = withTable(Backend(failOn = "bill_2")) { workflow ->
    val failure = runCatching { workflow.settleWholeTable(workflow.unpaidTableBills("t1"), "wechat") }.exceptionOrNull()
    val left = workflow.unpaidTableBills("t1")

    assertEquals("客人还没付款（409）", (failure as? ApiException)?.let(::apiErrorText))
    assertEquals(listOf("bill_2" to 5_000L), due(left))
    assertFalse("已全部结清" in tableCheckoutText("卡座一", left))
  }

  @Test
  fun anOrderWithoutABillIsBilledBeforeAddingUp() = withTable(Backend().apply { due["bill_3"] = 3_000L }) { workflow ->
    assertEquals(listOf("bill_1" to 8_000L, "bill_2" to 5_000L, "bill_3" to 3_000L), due(workflow.unpaidTableBills("t1")))
    assertEquals(16_000L, workflow.unpaidTableBills("t1").sumOf { it.remainingDueCent })
  }

  /** ENUM:221：账单异常期间等主管处置、不收款，钱还欠着，关台闸照拦。付清后才登记争议的（o_paid_disputed）不欠钱，不列。 */
  @Test
  fun aDisputedBillStaysListedAndIsNotCollected() {
    val backend = Backend(disputed = "bill_2").apply { due["bill_3"] = 3_000L }
    withTable(backend) { workflow ->
      val bills = workflow.unpaidTableBills("t1")
      assertEquals("卡座一 · 未结清 3 张，合计 ¥110.00\n账单 BB-bill_1　¥80.00\n账单 BB-bill_2　¥50.00（异常，等主管处置，现在不能收款）\n账单 BB-bill_3　¥30.00",
        tableCheckoutText("卡座一", bills))

      workflow.settleWholeTable(bills, "wechat")
      assertEquals(setOf("bill_1", "bill_3"), backend.paid, "异常那张不收，也不挡后面的")
      assertFalse("已全部结清" in tableCheckoutText("卡座一", workflow.unpaidTableBills("t1")))
    }
  }

  /** BSM:1059「并台期间全部原台位保持已开台并归属该合并台组」：点哪一张都列全组的，按下单先后；关台也是整组一起关。 */
  @Test
  fun joinedTablesAreCollectedTogetherFromEitherTable() {
    val backend = Backend(joined = true)
    withTable(backend) { workflow ->
      val all = listOf("bill_1" to 8_000L, "bill_4" to 6_000L, "bill_2" to 5_000L)
      assertEquals(all, due(workflow.unpaidTableBills("t1")))
      assertEquals(all, due(workflow.unpaidTableBills("t3")))

      backend.paid += setOf("bill_1", "bill_2")
      assertFalse("可以关台" in tableCheckoutText("卡座一", workflow.unpaidTableBills("t1")))
      backend.paid += "bill_4"
      assertEquals("卡座一 · 本桌已全部结清，可以关台", tableCheckoutText("卡座一", workflow.unpaidTableBills("t1")))
    }
  }

  /** BSM:1081「吧台直点每笔为一张独立账单」：几位客人的单并排挂在吧台位上，给了订单号只列、只结那一单，别人的还是未付。 */
  @Test
  fun aBarCounterOrderIsCollectedAlone() = withTable(Backend()) { workflow ->
    assertEquals(listOf("o_5", "o_6"), workflow.unpaidTableBills("counter").map { it.orderId })

    val mine = workflow.unpaidTableBills("counter", "o_6")
    assertEquals(listOf("bill_6" to 5_000L), due(mine))
    workflow.settleWholeTable(mine, "wechat")
    assertEquals(listOf("bill_5" to 8_000L), due(workflow.unpaidTableBills("counter")))
  }
}
