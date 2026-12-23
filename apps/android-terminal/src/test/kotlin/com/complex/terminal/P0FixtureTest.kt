package com.complex.terminal

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val LOGIN = "/api/v1/auth/login"
private const val APPROVE = "/api/v1/platform/supervisor-review/review_1/approve"

class P0FixtureTest {
  @Test
  fun loginRequestUsesOpenApiLoginNameField() {
    var loginBody: String? = null
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    server.createContext("/") { exchange ->
      loginBody = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
      sendJson(
        exchange,
        """
        {
          "access_token": "token_1",
          "refresh_token": "refresh_1",
          "session_id": "sess_1",
          "token_type": "Bearer",
          "user": {"id": "staff_1", "username": "p0_admin"}
        }
        """.trimIndent(),
      )
    }

    server.start()
    try {
      val api = TerminalApiClient("http://127.0.0.1:${server.address.port}")

      api.login("p0_admin", "secret")

      val request = Json.parseToJsonElement(assertNotNull(loginBody)).jsonObject
      assertTrue("login_name" in request)
      assertFalse("username" in request)
      assertEquals("p0_admin", request["login_name"]?.jsonPrimitive?.content)
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun createAccessUserRequestIncludesIdempotencyMetadata() {
    val stamp = 123456789L
    val mutationBodies = mutableListOf<Pair<String, String>>()
    val mutationTokens = mutableListOf<Pair<String, String?>>()
    var approvalBody: String? = null
    var accessUserBody: String? = null
    var spaceRequestCount = 0
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    server.createContext("/") { exchange ->
      val body = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
      if (exchange.requestMethod == "POST") {
        mutationTokens.add(exchange.requestURI.path to exchange.requestHeaders.getFirst("authorization"))
        if (exchange.requestURI.path !in setOf(LOGIN, APPROVE)) mutationBodies.add(exchange.requestURI.path to body)
      }
      val response = when {
        exchange.requestURI.path == LOGIN -> """{"access_token":"token_approver","user":{"id":"approver_1","username":"p0_approver"}}"""
        exchange.requestURI.path == APPROVE -> {
          approvalBody = body
          """{"review_id":"review_1","review_status":"approved"}"""
        }
        exchange.requestMethod == "GET" && exchange.requestURI.path == "/api/v1/ticketing/ticket-types/ticket_type_1/rule-versions" ->
          """{"items":[{"id":"ver_1","status":"pending_review","review_id":"review_1"}]}"""
        exchange.requestMethod != "POST" -> """{"error":"unexpected method"}"""
        exchange.requestURI.path == "/api/v1/platform/business-entities" -> """{"id":"org_1"}"""
        exchange.requestURI.path == "/api/v1/platform/merchants" -> """{"id":"merchant_1"}"""
        exchange.requestURI.path == "/api/v1/platform/projects" -> """{"id":"venue_1"}"""
        exchange.requestURI.path == "/api/v1/platform/spaces" -> {
          spaceRequestCount += 1
          if (spaceRequestCount == 1) """{"id":"area_1"}""" else """{"id":"point_1"}"""
        }
        exchange.requestURI.path == "/api/v1/access/users" -> {
          accessUserBody = body
          """{"id":"staff_1","username":"p0_android_staff_$stamp"}"""
        }
        exchange.requestURI.path == "/api/v1/ticketing/ticket-types" -> """{"id":"ticket_type_1"}"""
        exchange.requestURI.path == "/api/v1/ticketing/entitlement-templates" -> """{"id":"template_1"}"""
        exchange.requestURI.path == "/api/v1/ticketing/ticket-types/ticket_type_1/entitlements" -> """{}"""
        exchange.requestURI.path == "/api/v1/ticketing/ticket-types/ticket_type_1/publish" ->
          """{"id":"ticket_type_1","status":"draft","pending_rule_version_id":"ver_1"}"""
        exchange.requestURI.path == "/api/v1/ticketing/orders" -> """{"id":"order_1"}"""
        exchange.requestURI.path == "/api/v1/ticketing/orders/order_1/issue" ->
          """{"issued_entitlements":[{"entitlement_code":"ENT-1"}]}"""
        else -> """{"error":"unexpected path","path":"${exchange.requestURI.path}"}"""
      }
      sendJson(exchange, response)
    }

    server.start()
    try {
      val api = TerminalApiClient("http://127.0.0.1:${server.address.port}")
      api.accessToken = "token_admin"
      P0Fixture(api, stamp, "p0_approver", "secret").create()

      assertEquals(12, mutationBodies.size)
      for ((path, body) in mutationBodies) {
        val request = Json.parseToJsonElement(body).jsonObject
        assertTrue("idempotency_key" in request, "$path fixture request must include idempotency_key")
        assertTrue("operator_note" in request, "$path fixture request must include operator_note")
      }

      val request = Json.parseToJsonElement(assertNotNull(accessUserBody)).jsonObject
      assertEquals("android_p0_access_user_$stamp", request["idempotency_key"]?.jsonPrimitive?.content)
      assertEquals("Android P0 fixture setup", request["operator_note"]?.jsonPrimitive?.content)
      assertEquals("venue_1", request.text("organization_id"), "账号挂项目编号")
      assertEquals("outsourced_vendor", request.text("account_type"), "员工账号只能由注册审批生成")

      val requestsByPath = mutationBodies.groupBy(
        keySelector = { it.first },
        valueTransform = { Json.parseToJsonElement(it.second).jsonObject },
      )
      val businessEntityRequest = assertNotNull(requestsByPath["/api/v1/platform/business-entities"]?.single())
      assertTrue("entity_name" in businessEntityRequest)
      assertTrue(businessEntityRequest.text("entity_role") in setOf("platform", "project_company", "management_company"), "主体角色只收现行三类")
      assertEquals("venue_1", businessEntityRequest.text("project_id"))

      val merchantRequest = assertNotNull(requestsByPath["/api/v1/platform/merchants"]?.single())
      assertTrue("merchant_name" in merchantRequest)
      assertFalse(merchantRequest.text("merchant_type") in setOf(null, "other"), "「其他」业态必须另指定主管公司")
      assertEquals("venue_1", merchantRequest.text("project_id"))
      for (field in listOf("business_entity_id", "contract_entity_id", "settlement_entity_id")) {
        assertEquals("org_1", merchantRequest.text(field), field)
      }

      val projectRequest = assertNotNull(requestsByPath["/api/v1/platform/projects"]?.single())
      assertTrue("name" in projectRequest)
      assertTrue("venue_type" in projectRequest)
      assertFalse("merchant_id" in projectRequest)
      val order = mutationBodies.map { it.first }
      assertTrue(order.indexOf("/api/v1/platform/projects") < order.indexOf("/api/v1/platform/business-entities"), "先建项目再建主体")
      assertTrue(order.indexOf("/api/v1/platform/business-entities") < order.indexOf("/api/v1/platform/merchants"), "先建主体再建商户")

      val spaceRequests = assertNotNull(requestsByPath["/api/v1/platform/spaces"])
      assertEquals(2, spaceRequests.size)
      for (spaceRequest in spaceRequests) {
        assertTrue("space_name" in spaceRequest)
        assertTrue("space_type" in spaceRequest)
      }

      val ticketTypeRequest = assertNotNull(requestsByPath["/api/v1/ticketing/ticket-types"]?.single())
      assertTrue("ticket_name" in ticketTypeRequest)
      assertTrue("base_calendar_price_mode" in ticketTypeRequest)
      assertTrue("weekday_price_cent" in ticketTypeRequest)
      assertFalse("productName" in ticketTypeRequest)
      assertFalse("priceAmount" in ticketTypeRequest)

      val entitlementTemplateRequest =
        assertNotNull(requestsByPath["/api/v1/ticketing/entitlement-templates"]?.single())
      assertTrue("entitlement_type" in entitlementTemplateRequest)
      assertTrue("default_total_times" in entitlementTemplateRequest)
      assertTrue("default_value_cent" in entitlementTemplateRequest)
      assertFalse("entitlementType" in entitlementTemplateRequest)
      assertFalse("defaultValueAmount" in entitlementTemplateRequest)

      val ticketTypeEntitlementRequest =
        assertNotNull(requestsByPath["/api/v1/ticketing/ticket-types/ticket_type_1/entitlements"]?.single())
      assertTrue("entitlement_template_id" in ticketTypeEntitlementRequest)
      assertTrue("total_times" in ticketTypeEntitlementRequest)
      assertTrue("value_amount_cent" in ticketTypeEntitlementRequest)
      assertEquals("9900", ticketTypeEntitlementRequest.text("component_price_cent"), "发布前须填各业态价")
      for (field in listOf("weekday_price_cent", "weekend_price_cent", "holiday_price_cent")) {
        assertEquals("9900", ticketTypeRequest.text(field), "售价须等于各业态价之和：$field")
      }
      assertFalse("entitlementTemplateId" in ticketTypeEntitlementRequest)
      assertFalse("valueAmount" in ticketTypeEntitlementRequest)

      // 768-R2（第十八批裁决 74）：发布只是提交审批，须由审批人批准后才下单。
      val publishRequest =
        assertNotNull(requestsByPath["/api/v1/ticketing/ticket-types/ticket_type_1/publish"]?.single())
      assertEquals("approver_1", publishRequest.text("final_approver_id"))
      assertEquals("approved", Json.parseToJsonElement(assertNotNull(approvalBody, "没有批准票种上架")).jsonObject.text("decision"))
      val posted = mutationTokens.map { it.first }
      assertTrue(posted.indexOf(APPROVE) in posted.indexOf("/api/v1/ticketing/ticket-types/ticket_type_1/publish")..posted.indexOf("/api/v1/ticketing/orders"),
        "发布、批准、下单须依次进行")
      assertEquals("Bearer token_approver", mutationTokens.single { it.first == APPROVE }.second)
      assertEquals("Bearer token_admin", mutationTokens.single { it.first == "/api/v1/ticketing/orders" }.second)

      // AUD-019：direct 出票已退役——夹具走真实订单链（发布→下单→按单出票）。
      val orderRequest =
        assertNotNull(requestsByPath["/api/v1/ticketing/orders"]?.single())
      assertTrue("ticket_type_id" in orderRequest)
      assertTrue("sales_channel" in orderRequest)
      val issueRequest =
        assertNotNull(requestsByPath["/api/v1/ticketing/orders/order_1/issue"]?.single())
      assertTrue("reason" in issueRequest)
      assertFalse("purchaserName" in issueRequest)
    } finally {
      server.stop(0)
    }
  }

  /** 768-R2：缺审批账号时一条数据都不造，直接说缺什么。 */
  @Test
  fun missingApproverAccountIsReportedBeforeAnyRequest() {
    val api = TerminalApiClient("http://127.0.0.1:1")

    val noName = assertFailsWith<IllegalArgumentException> { P0Fixture(api, 1L, null, "secret").create() }
    val noPassword = assertFailsWith<IllegalArgumentException> { P0Fixture(api, 1L, "p0_approver", " ").create() }

    assertTrue("P0_APPROVER_USERNAME" in noName.message.orEmpty())
    assertTrue("P0_APPROVER_PASSWORD" in noPassword.message.orEmpty())
  }

  private fun JsonObject.text(field: String): String? = this[field]?.jsonPrimitive?.content

  private fun sendJson(exchange: HttpExchange, body: String) {
    val bytes = body.toByteArray(StandardCharsets.UTF_8)
    exchange.responseHeaders.add("content-type", "application/json")
    exchange.sendResponseHeaders(200, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }
}
