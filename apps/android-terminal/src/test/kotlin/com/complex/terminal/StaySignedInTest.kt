package com.complex.terminal

// 文件版本：V0.01

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 第 856 条 856-R1（操作员 2026-12-22「安卓设备只要不点退出，那么就一直保持登录状态。但是，如果工作人员点了下班打卡，或者交还了工作手机，
 * 那么所有的他登录的设备就自动退出了。」；BSM:552、1630）：登录与设备绑定存在本机，重启读回；换人登录、退出登录不清绑定；
 * 服务端撤销登录后本机下一次被拒即回登录页；设备确实没绑定而登录人有绑定权限才进绑定页。
 */
class StaySignedInTest {
  private class Vault : LocalVault {
    val kept = mutableMapOf<String, String>()
    override fun read(key: String) = kept[key]
    override fun write(key: String, value: String?) { if (value == null) kept.remove(key) else kept[key] = value }
  }

  private data class Req(val path: String, val body: String, val type: String?, val device: String?)

  /** 假后端：[phoneBound] 为假时带签名的请求一律按未绑定拒；[sessionAlive] 为假时登录已被撤销；[grants] 为本人权限。 */
  private class Backend {
    var phoneBound = true
    var sessionAlive = true
    var grants = listOf("ticketing.verify")
    val requests = mutableListOf<Req>()

    fun answer(req: Req): Pair<Int, String> = when {
      req.path == "/api/v1/auth/login" -> {
        val name = Regex("\"login_name\":\"([^\"]+)\"").find(req.body)!!.groupValues[1]
        200 to """{"access_token":"tok_$name","session_id":"ses_$name","user":{"id":"usr_$name","username":"$name"}}"""
      }
      !phoneBound && req.device != null -> 403 to """{"detail_code":"DEVICE_CREDENTIAL_INVALID","message":"设备凭据校验未通过：device_not_bound"}"""
      !sessionAlive -> 401 to """{"code":"UNAUTHORIZED","detail_code":"UNAUTHENTICATED","message":"unauthorized"}"""
      req.path == "/api/v1/access/effective-permissions" -> 200 to """{"grants":[${grants.joinToString(",") { "\"$it\"" }}],"denies":[],"wildcard":false}"""
      req.path == "/api/v1/terminals/staff-app-functions" -> 200 to """{"terminal_type":"staff_work_phone","functions":["verify"]}"""
      req.path == "/api/v1/terminals/devices/bind" -> 200 to """{"id":"dev_1","device_code":"WP-1","location_point_id":"point_1","status":"bound"}"""
      req.path == "/api/v1/ticketing/verifications" -> 200 to """{"id":"v1","verification_no":"V-1","status":"success"}"""
      else -> 200 to "{}"
    }
  }

  private fun withBackend(block: (Backend, String) -> Unit) {
    val backend = Backend()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
      val req = Req(exchange.requestURI.path, exchange.requestBody.readBytes().toString(Charsets.UTF_8),
        exchange.requestHeaders.getFirst("X-Terminal-Type"), exchange.requestHeaders.getFirst("X-Device-Id"))
      backend.requests += req
      val (status, data) = backend.answer(req)
      val bytes = (if (status == 200) """{"code":"OK","data":$data}""" else data).toByteArray(Charsets.UTF_8)
      exchange.sendResponseHeaders(status, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try { block(backend, "http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
  }

  /** 一次应用启动：同一份本机存储重建接口、仓与流程；[declared] 为真时本机已声明工作手机身份并带签名。 */
  private fun launch(url: String, vault: Vault, declared: Boolean = true): Triple<TerminalApiClient, InMemoryLocalStore, TerminalWorkflow> {
    val api = TerminalApiClient(url)
    if (declared) { api.terminalType = "staff_work_phone"; api.deviceId = "WP-1"; api.deviceSigner = { "sig" } }
    val store = InMemoryLocalStore(vault)
    return Triple(api, store, TerminalWorkflow(api, store))
  }

  private val bindRequest = BindDeviceRequest(deviceId = "WP-1", boundSpaceId = "space_1", staffId = "sp_1")

  @Test
  fun bindingSurvivesRestartAndTheNextEmployeeCanVerify() = withBackend { backend, url ->
    val vault = Vault()
    launch(url, vault).let { (_, _, workflow) -> workflow.login("admin", "pw"); workflow.bindDevice(bindRequest) }

    val (_, store, workflow) = launch(url, vault)
    workflow.login("inspector", "pw")
    val verified = runCatching { workflow.verifyOnline("QR-1").status }.getOrElse { it.message }

    assertEquals("success", verified)
    assertEquals("bound", store.binding?.status)
    assertTrue("\"device_id\":\"dev_1\"" in backend.requests.last().body, backend.requests.last().body)
  }

  @Test
  fun loginSurvivesRestartUntilLogoutWhichKeepsTheBinding() = withBackend { backend, url ->
    val vault = Vault()
    launch(url, vault).let { (_, _, workflow) -> workflow.login("inspector", "pw"); workflow.bindDevice(bindRequest) }

    val (api, store, workflow) = launch(url, vault)
    assertTrue(workflow.resumeSession(), "重启后应读回登录")
    assertEquals("tok_inspector", api.accessToken)
    assertEquals("usr_inspector", store.session?.staffId)

    workflow.logout()
    assertEquals("/api/v1/auth/logout", backend.requests.last().path)
    assertTrue("\"session_id\":\"ses_inspector\"" in backend.requests.last().body, backend.requests.last().body)
    assertNull(api.accessToken)
    val (_, restarted, again) = launch(url, vault)
    assertEquals(false, again.resumeSession())
    assertEquals("bound", restarted.binding?.status)
  }

  /** 设备管理员把手机绑给别人后自己点退出：带签名会被当「设备不是本人的」拒掉，服务端那条登录就一直留着；退出登录同登录一样不带签名。 */
  @Test
  fun logoutRevokesTheLoginEvenWhenThePhoneNowBelongsToSomeoneElse() = withBackend { backend, url ->
    val (_, _, workflow) = launch(url, Vault())
    workflow.login("admin", "pw")
    backend.phoneBound = false

    workflow.logout()

    assertEquals("/api/v1/auth/logout" to null, backend.requests.last().let { it.path to it.device })
  }

  /** 登录时报本端类型，服务端才按安卓终端保持登录；还没绑定的新手机按工作手机报，平板、一体机、私人手机按本机类型报。 */
  @Test
  fun loginDeclaresTheTerminalSoTheServerKeepsItSignedIn() = withBackend { backend, url ->
    launch(url, Vault(), declared = false).third.login("a", "pw")
    launch(url, Vault()).let { (api, _, workflow) -> api.terminalType = "tablet"; workflow.login("b", "pw") }

    assertEquals(listOf(true, true), backend.requests.zip(listOf("staff_work_phone", "tablet")).map { (r, t) -> "\"terminal_type\":\"$t\"" in r.body })
  }

  @Test
  fun revokedLoginSendsTheEmployeeBackToSignInWhileOtherRefusalsDoNot() = withBackend { backend, url ->
    val (api, store, workflow) = launch(url, Vault())
    workflow.login("inspector", "pw")
    val refused = ApiException(403, "/x", """{"detail_code":"DEVICE_CREDENTIAL_INVALID","message":"设备凭据校验未通过：device_not_bound"}""")

    assertEquals(false, workflow.loginEndedBy(ApiException(403, "/x", """{"detail_code":"PERMISSION_DENIED","message":"无权"}""")))
    assertEquals(false, workflow.loginEndedBy(refused), "设备被拒但登录还有效，不退出")
    assertEquals(false, workflow.loginEndedBy(java.io.IOException("断网")))
    assertEquals("tok_inspector", api.accessToken)

    backend.sessionAlive = false
    backend.phoneBound = false // 交还后设备同时不再有效：带签名的请求只看得到设备被拒
    assertTrue(workflow.loginEndedBy(refused), "登录已被撤销应退出")
    assertNull(api.accessToken)
    assertNull(store.session)
  }

  @Test
  fun onlyAnUnboundPhoneSendsAnAuthorizedEmployeeToTheBindingScreen() = withBackend { backend, url ->
    fun asks(declared: Boolean, bound: Boolean, vararg grants: String): Boolean {
      backend.phoneBound = true
      val (_, _, workflow) = launch(url, Vault(), declared)
      workflow.login("inspector", "pw")
      if (declared) workflow.bindDevice(bindRequest)
      backend.phoneBound = bound
      backend.grants = grants.toList()
      return workflow.needsDeviceBinding()
    }

    assertEquals(listOf(true, false, true, false, false), listOf(
      asks(declared = false, bound = false, "terminal.device.bind"),
      asks(declared = false, bound = false, "ticketing.verify"),
      asks(declared = true, bound = false, "terminal.device.bind"),
      asks(declared = true, bound = false, "ticketing.verify"),
      asks(declared = true, bound = true, "terminal.device.bind"),
    ))
  }

  /** 交还后本机旧凭证已失效：重新绑定、登记公钥、核本人权限不带签名，否则一律被当未绑定设备拒掉；每次绑定用新编号，归还后同一人再领不返回上一次的结果。 */
  @Test
  fun aReturnedPhoneCanBeBoundAgain() = withBackend { backend, url ->
    val (api, _, workflow) = launch(url, Vault())
    workflow.login("admin", "pw")
    workflow.bindDevice(bindRequest)
    backend.phoneBound = false
    val again = runCatching {
      workflow.bindDevice(bindRequest)
      api.registerDeviceSigningKey("WP-1", "PUB", "k1", "staff_work_phone")
    }.exceptionOrNull()?.message

    assertNull(again)
    val keys = backend.requests.filter { it.path.endsWith("/bind") }.map { Regex("\"idempotency_key\":\"([^\"]*)\"").find(it.body)!!.groupValues[1] }
    assertEquals(2, keys.toSet().size, "两次绑定应是两个编号：$keys")
  }
}
