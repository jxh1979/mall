package com.complex.terminal

// 文件版本：V0.02

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * 第十八批 W 段第 193 条 193-R1（PGM:287「可以不用中文的只有四样，没有第五样：单据号、设备编号、二维码内容、系统内部标识符。
 * 这四样之外，凡是展示给人看的文字一律中文，不得以“这是标识”为由保留英文。」；决策台账 DEC-R3B-2026-08-04-12）：
 * 失败提示末尾括号只留状态码，接口路径不上屏（只记设备日志）。
 */
class ApiErrorTextTest {
  private fun shown(status: Int, body: String) = apiErrorText(ApiException(status, "/api/v1/bar/bills/bill_1/settle", body))
  private fun assertNoLetters(text: String) = assertFalse(text.any { it in 'A'..'Z' || it in 'a'..'z' }, text)

  @Test
  fun conflictShowsTheServerReasonAndOnlyTheStatusCode() {
    val text = shown(409, """{"code":"CONFLICT","message":"账单已结清，不能重复结账"}""")
    assertEquals("账单已结清，不能重复结账（409）", text)
    assertNoLetters(text)
  }

  @Test
  fun unauthorizedNotFoundAndServerErrorCarryNoInterfacePath() {
    listOf(
      shown(401, """{"code":"UNAUTHORIZED","message":"unauthorized"}""") to "请重新登录（401）",
      shown(404, """{"code":"NOT_FOUND","message":"not found"}""") to "数据不存在（404）",
      shown(500, "Internal Server Error") to "服务暂时不可用，请稍后重试（500）",
    ).forEach { (text, expected) ->
      assertEquals(expected, text)
      assertNoLetters(text)
    }
  }

  /** 第 1292 条 1292-R1：登录失败的四种原因照显服务端的中文说明，不一律说成「请重新登录」；会话失效照旧。 */
  @Test
  fun signInFailuresKeepTheServerReason() {
    fun login(code: String, message: String) = shown(401, """{"code":"UNAUTHORIZED","detail_code":"$code","message":"$message"}""")

    assertEquals(
      listOf("用户名或密码不正确（401）", "登录失败次数过多，请 15 分钟后再试（401）", "账号已停用（401）", "短信验证码不正确或已过期（401）", "请重新登录（401）", "请重新登录（401）"),
      listOf(login("INVALID_CREDENTIALS", "用户名或密码不正确"), login("ACCOUNT_LOCKED", "登录失败次数过多，请 15 分钟后再试"),
        login("USER_NOT_ACTIVE", "账号已停用"), login("CUSTOMER_OTP_INVALID", "短信验证码不正确或已过期"),
        login("UNAUTHENTICATED", "请先登录"), login("INVALID_CREDENTIALS", "")),
    )
  }
}
