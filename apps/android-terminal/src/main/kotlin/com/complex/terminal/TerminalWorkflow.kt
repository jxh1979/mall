package com.complex.terminal

// 文件版本：V0.12

import java.util.UUID

class TerminalWorkflow(
  internal val api: TerminalApiClient,
  private val store: InMemoryLocalStore,
  // 第十八批 BO 段第 261 条 261-B06-R1：按一次操作持有请求编号的登记表（在线核销、点酒下单；一体机下单、领取与券核销经界面传入同一张表）。
  val operationKeys: TerminalOperationKeys = TerminalOperationKeys(),
) {
  var networkOnline: Boolean = true

  fun login(username: String, password: String): TerminalSession {
    requireOnline()
    // 第 856 条 856-R1：报本端类型，服务端按安卓终端保持登录；还没绑定的新手机按工作手机报。
    val response = api.login(username, password, api.terminalType ?: WORK_PHONE)
    api.accessToken = response.accessToken
    val session = TerminalSession(
      accessToken = response.accessToken,
      staffId = response.user.id,
      username = response.user.username,
      sessionId = response.sessionId,
    )
    store.saveSession(session)
    operationKeys.operator(response.user.id)
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.login",
        summary = "终端员工登录",
        payload = mapOf("username" to username),
        occurredAt = nowIso(),
      ),
    )
    return session
  }

  /** 856-R1（操作员 2026-12-22「安卓设备只要不点退出，那么就一直保持登录状态。」）：重启后接着用本机保存的登录，没有返回 false。 */
  fun resumeSession(): Boolean {
    val saved = store.session ?: return false
    api.accessToken = saved.accessToken
    operationKeys.operator(saved.staffId)
    return true
  }

  /** 856-R1：点「退出登录」——当场清掉本机的（设备绑定留着），再由 [run] 执行撤服务端这一条登录；撤不成（断网、设备已被收回）不影响本机退出。 */
  fun logout(run: (() -> Unit) -> Unit = { it() }) {
    val leaving = store.session
    endSession()
    leaving?.takeIf { it.sessionId.isNotBlank() }?.let { run { runCatching { api.asStaff(it.accessToken) { api.logout(it.sessionId) } } } }
  }

  private fun endSession() {
    store.clearSensitiveData()
    api.accessToken = null
  }

  /**
   * 856-R1（「点了下班打卡，或者交还了工作手机，那么所有的他登录的设备就自动退出了」；后台停用、重置密码同样立即作废）：请求被拒时核一次常驻登录还在不在，
   * 已作废就清掉本机登录并返回 true，由界面回登录页。交还后的手机只看得到「设备未绑定」，所以设备被拒也核；断网不算失效。
   */
  fun loginEndedBy(error: Throwable): Boolean {
    val before = store.session ?: return false
    if (error !is ApiException || (error.statusCode != 401 && apiDetailCode(error) != "DEVICE_CREDENTIAL_INVALID")) return false
    val ended = (runCatching { api.effectivePermissions() }.exceptionOrNull() as? ApiException)?.statusCode == 401
    if (!ended || store.session !== before) return false
    endSession()
    return true
  }

  /** 856-R1：工作手机确实没绑定（没绑过、已交还或被后台收回）而登录人有绑定权限，先进绑定页；绑给别人的手机不算没绑定。 */
  fun needsDeviceBinding(): Boolean {
    if ((api.terminalType ?: WORK_PHONE) != WORK_PHONE) return false
    val unbound = api.terminalType == null || store.binding?.status != "bound" ||
      (runCatching { api.staffAppFunctions() }.exceptionOrNull() as? ApiException)?.responseBody?.contains("device_not_bound") == true
    return unbound && runCatching { "terminal.device.bind" in api.effectivePermissions().grants }.getOrDefault(false)
  }

  fun bindDevice(request: BindDeviceRequest): DeviceBinding {
    requireOnline()
    // 856-R1：没给编号的每次绑定是一次新操作（没拿到结果再点沿用原编号）；改前按设备与点位固定，归还后同一人再领会返回上一次的结果、绑不上。
    val binding = if (request.idempotencyKey.isNotBlank()) api.bindDevice(request)
      else operationKeys.submit("device-bind", request, "device-bind") { key -> api.bindDevice(request.copy(idempotencyKey = key)) to api.lastReplayedNotice.get() }
    store.saveBinding(binding)
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.device.bound.local",
        summary = "终端本地保存设备绑定",
        payload = mapOf("deviceCode" to request.deviceId),
        occurredAt = nowIso(),
      ),
    )
    return binding
  }

  fun previewOnline(entitlementCode: String): PreviewResponse {
    requireOnline()
    val binding = requireNotNull(store.binding) { "device binding is missing" }
    return api.preview(
      VerificationRequest(
        idempotencyKey = newClientTaskId("online-preview"),
        credentialPayload = entitlementCode,
        deviceId = binding.id,
        pointId = binding.locationPointId ?: binding.deviceCode,
        businessContext = mapOf("scenario" to "ticket_checkin"),
      ),
    )
  }

  // 第十八批 Q 段第 149 条 149-R1：扫码即核销（ENUM:43「检票环节内部为一次动作：扫码即核销，不设先预检、后确认的两次操作，也不设「预检通过」中间态。」；DEC-R6-08）。
  // 这里只读本票人脸处置（TK-06 capture / match），不是员工的一次操作；读失败按不需要人脸处理，结果以核销为准。
  fun faceBindingFor(code: String): String? = runCatching { previewOnline(code).faceBinding }.getOrNull()

  fun verifyOnline(
    entitlementCode: String,
    faceCapture: String? = null,
    faceConsentAccepted: Boolean? = null,
  ): VerificationResponse {
    requireOnline()
    val session = requireNotNull(store.session) { "terminal session is missing" }
    val binding = requireNotNull(store.binding) { "device binding is missing" }
    // 第十八批 BO 段第 261 条 261-B06-R1（PGM:303、PGM:528⑤）：请求编号由登记表的在线核销单槽给（[TerminalOperationKeys.verify]）。
    val response = operationKeys.verify(
      VerificationRequest(
        idempotencyKey = "",
        credentialPayload = entitlementCode,
        deviceId = binding.id,
        pointId = binding.locationPointId ?: binding.deviceCode,
        businessContext = mapOf(
          "scenario" to "ticket_checkin",
          "staff_id" to session.staffId,
        ),
        faceCapture = faceCapture,
        faceConsentAccepted = faceConsentAccepted,
      ),
      "online-verification",
    ) { request -> api.verify(request) to api.lastReplayedNotice.get() }
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.verification.online",
        summary = "终端在线核销完成",
        payload = mapOf("entitlementCode" to entitlementCode, "verificationNo" to response.verificationNo),
        occurredAt = nowIso(),
      ),
    )
    return response
  }

  // 第十八批 Q 段第 150 条 150-R2（BSM:552「进场之后，工作手机扫客人二维码核销各酒吧入场、赠饮、游乐等场内权益……」；
  // ENUM:36「卡座免通票入场名额只授予所预定卡座对应的那一家酒吧的入场资格……」）：
  // 扫到邀请函成员入场码，按码中订台号送订台入场核验，酒吧取本机所属商户（酒吧即商户）；服务端已留痕，不另记本地事件。
  fun invitationEntryVerifyOnline(code: String): BarInvitationEntryRecord {
    requireOnline()
    requireNotNull(store.session) { "terminal session is missing" }
    val binding = requireNotNull(store.binding) { "device binding is missing" }
    val reservationId = checkNotNull(invitationEntryReservationId(code)) { "不是邀请函入场码" }
    val barId = checkNotNull(binding.merchantId?.takeIf { it.isNotBlank() }) { "本机未设置所属酒吧，不能核邀请函入场" }
    return api.verifyInvitationEntry(
      reservationId,
      VerificationRequest(
        idempotencyKey = newClientTaskId("invitation-entry"),
        credentialPayload = code,
        deviceId = binding.id,
        pointId = binding.locationPointId ?: binding.deviceCode,
        businessContext = mapOf("bar_id" to barId),
      ),
    )
  }

  fun reportDeviceEvents(): EventBatchResponse {
    requireOnline()
    val binding = requireNotNull(store.binding) { "device binding is missing" }
    val events = store.pendingEvents()
    if (events.isEmpty()) return EventBatchResponse(accepted = 0, receivedAt = nowIso())

    val response = api.reportEvents(
      EventBatchRequest(
        idempotencyKey = stableIdempotencyKey(
          "events",
          binding.deviceCode,
          events.joinToString("|") { "${it.eventType}:${it.occurredAt}" },
        ),
        deviceCode = binding.deviceCode,
        staffId = store.session?.staffId,
        events = events,
      ),
    )
    store.clearEvents()
    return response
  }

  fun returnDevice(reason: String? = null): ReturnDecision {
    requireOnline()
    val binding = requireNotNull(store.binding) { "device binding is missing" }
    val returned = api.returnDevice(
      DeviceReturnRequest(
        idempotencyKey = returnIdempotencyKey(binding.deviceCode, reason),
        deviceCode = binding.deviceCode,
        staffId = store.session?.staffId,
        hasPendingTasks = false,
        reason = reason,
      ),
    )
    store.clearSensitiveData()
    return ReturnDecision(ReturnStatus.RETURNED, returned.status)
  }

  // -------------------------------------------------------------------------
  // 游乐入口核销：工作手机在线核销游乐权益；失败或断网只提示，不入队（BSM:800「核销必须在线、不做离线核销」）。
  // 第十八批 Q 段第 146 条 146-R1（BSM:552「工作手机扫客人二维码核销各酒吧入场、赠饮、游乐等场内权益」；BSM:766「票里的游乐权益到项目入口核销。」）：
  // 走票务核销入口，项目由入口点位或设备定位、场次取当前开放场次，端上不传项目与场次；scenario 只作留痕，服务端不读。
  // -------------------------------------------------------------------------
  fun amusementVerifyOnline(entitlementCode: String): VerificationResponse {
    requireOnline()
    val session = requireNotNull(store.session) { "terminal session is missing" }
    val binding = requireNotNull(store.binding) { "device binding is missing" }
    // 261-B06-R1：与门票在线核销共用登记表的在线核销单槽（[TerminalOperationKeys.verify]）。
    val response = operationKeys.verify(
      VerificationRequest(
        idempotencyKey = "",
        credentialPayload = entitlementCode,
        deviceId = binding.id,
        pointId = binding.locationPointId ?: binding.deviceCode,
        businessContext = mapOf(
          "scenario" to "amusement_entry",
          "staff_id" to session.staffId,
        ),
      ),
      "amusement-verification",
    ) { request -> api.verify(request) to api.lastReplayedNotice.get() }
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.amusement.verification.online",
        summary = "游乐入口在线核销完成",
        payload = mapOf("entitlementCode" to entitlementCode, "result" to response.status),
        occurredAt = nowIso(),
      ),
    )
    return response
  }

  // -------------------------------------------------------------------------
  // 游乐检修：提交检修记录 -> 主管确认恢复运营。
  // 第十八批 N 段第 120 条 120-R6（BSM:992「工程师可在授权后填写游乐设施定期检修记录，检修单位作为供应商记录。」；BSM:993）：
  // 来源终端取本机终端类型（kiosk、staff_work_phone 都在服务端闭集内），检修单位、检修人员必填；定期检修同一设备会反复提交，
  // 每次提交新幂等键（服务端检修记录号由幂等键派生，固定键会把上一次的记录覆盖）；确认人由服务端取当前登录主管。
  // -------------------------------------------------------------------------
  fun submitAmusementMaintenance(
    projectId: String,
    deviceId: String?, // 第十八批裁决 97⑩：为空即整个项目（项目级检修，不发 device_id）
    maintenanceVendorId: String,
    engineerName: String,
    result: String,
    exceptionNote: String? = null,
    engineerId: String? = null,
    locationPointId: String? = null,
  ): AmusementMaintenanceRecord {
    requireOnline()
    val record = api.submitAmusementMaintenance(
      AmusementMaintenanceRecordRequest(
        idempotencyKey = UUID.randomUUID().toString(),
        projectId = projectId,
        deviceId = deviceId,
        locationPointId = locationPointId ?: store.binding?.locationPointId,
        maintenanceVendorId = maintenanceVendorId,
        engineerId = engineerId ?: store.session?.staffId,
        engineerName = engineerName,
        maintenanceAt = nowIso(),
        result = result,
        exceptionNote = exceptionNote,
        sourceTerminal = api.terminalType,
      ),
    )
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.amusement.maintenance.submitted",
        summary = "游乐检修记录已提交",
        payload = mapOf("deviceId" to (deviceId ?: "整个项目"), "result" to result, "recordId" to record.id),
        occurredAt = nowIso(),
      ),
    )
    return record
  }

  fun confirmAmusementMaintenanceResume(
    recordId: String,
    remark: String? = null,
  ): AmusementMaintenanceRecord {
    requireOnline()
    val record = api.confirmAmusementMaintenanceResume(
      recordId,
      AmusementMaintenanceResumeRequest(
        idempotencyKey = stableIdempotencyKey("amusement-maintenance-resume", recordId),
        remark = remark,
      ),
    )
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.amusement.maintenance.resumed",
        summary = "游乐检修主管确认恢复运营",
        payload = mapOf("recordId" to recordId, "status" to record.status),
        occurredAt = nowIso(),
      ),
    )
    return record
  }

  /**
   * 第十八批 BS 段第 373 条 373-R5（BSM:1300「巡检必须按点位顺序完成，缺一个点位、上一个点位就不能通过」；第十八批裁决 76「巡检员用工作手机
   * 按顺序扫码后记结果，扫错码或跳点都记不上」）：记一个游乐巡检点位；顺序与点位码由服务端判，拒绝原样抛出。
   */
  fun checkAmusementInspectionPoint(
    projectId: String,
    seq: Int,
    pointCode: String,
    result: String,
    note: String? = null,
  ): AmusementInspectionPoints {
    requireOnline()
    return api.checkAmusementInspectionPoint(
      projectId,
      seq,
      AmusementInspectionPointCheckRequest(
        idempotencyKey = UUID.randomUUID().toString(),
        pointCode = pointCode,
        result = result,
        note = note,
      ),
    )
  }

  // -------------------------------------------------------------------------
  // 酒吧一体机/平板：点酒下单 -> （针对账单）支付意图 -> 结算。
  // -------------------------------------------------------------------------
  fun createBarOrder(
    barId: String,
    items: List<Map<String, String>>,
    tableId: String? = null,
    reservationId: String? = null,
    paymentMode: String? = null,
  ): BarOrderRecord {
    requireOnline()
    // 261-B06-R1：点酒下单按一次操作沿用请求编号（槽 bar-order，内容＝去掉编号的下单请求）。
    val content = BarOrderRequest(
      idempotencyKey = "",
      barId = barId,
      tableId = tableId,
      reservationId = reservationId,
      items = items,
      paymentMode = paymentMode,
    )
    val order = operationKeys.submit("bar-order", content, "bar-order") { key ->
      api.createBarOrder(content.copy(idempotencyKey = key)) to api.lastReplayedNotice.get()
    }
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.bar.order.created",
        summary = "酒吧终端点酒下单",
        payload = mapOf("barId" to barId, "orderId" to order.id, "status" to order.status),
        occurredAt = nowIso(),
      ),
    )
    return order
  }

  /** 由订单生成账单（按桌整单结账前置步）。 */
  fun createBarOrderBill(orderId: String): BarBillRecord {
    requireOnline()
    val bill = api.createBarOrderBill(
      orderId,
      BarOrderBillCreateRequest(
        idempotencyKey = stableIdempotencyKey("bar-order-bill", orderId),
        operatorNote = "Android terminal bar order bill",
      ),
    )
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.bar.bill.created",
        summary = "酒吧终端由订单生成账单",
        payload = mapOf("orderId" to orderId, "billId" to bill.id),
        occurredAt = nowIso(),
      ),
    )
    return bill
  }

  fun createBarPaymentIntent(
    billId: String,
    amountCent: Long,
    channel: String,
    currency: String = "CNY",
  ): PaymentIntentRecord {
    requireOnline()
    val intent = api.createBarPaymentIntent(
      billId,
      PaymentIntentRequest(
        idempotencyKey = stableIdempotencyKey("bar-pay-intent", billId, amountCent.toString(), channel),
        operatorNote = "Android terminal bar payment intent",
        businessOrderType = "bar_bill",
        businessOrderId = billId,
        amountCent = amountCent,
        currency = currency,
        channel = channel,
      ),
    )
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.bar.payment_intent.created",
        summary = "酒吧终端创建支付意图",
        payload = mapOf("billId" to billId, "intentId" to intent.id, "status" to intent.status),
        occurredAt = nowIso(),
      ),
    )
    return intent
  }

  /**
   * 第十八批 P 段第 137 条 137-R1（BSM:945「平板生成支付二维码给客人手机扫码，或扫描客人手机付款码。」；BSM:1028「支付优先使用线上支付……」）：
   * 平板与工作手机扫码结账——按账单剩余应收建支付意图，结账带意图编号 payment_id（现金 / POS 没有线上付款意向，取本次登记的幂等键，见 KioskPayment）。
   */
  fun settleBarBillByScan(bill: BarBillRecord, channel: String, memberPhone: String? = null): BarBillRecord {
    val amount = bill.remainingDueCent
    if (amount <= 0) {
      // 复核修正（BSM:1064「……以该笔留款抵付的部分不重复收款、不重复确认收入。」）：留款抵完、剩余应收为 0 不建支付意图（服务端金额须大于 0），
      // 没有线上付款意向，取本次结账幂等键作 payment_id，由服务端「剩余应收≤0 即关单」分支结清。
      return settleBarBill(bill.id, 0, channel, paymentId = null, memberPhone = memberPhone)
    }
    val intent = createBarPaymentIntent(bill.id, amount, channel)
    return settleBarBill(bill.id, amount, channel, paymentId = intent.id, memberPhone = memberPhone)
  }

  /**
   * 1338-R1（BSM:1070 反结后「按更正后的账单重新收款」）：编号按一次操作取——反结后同一张账单按同样金额重收是另一次，不能回放第一次的结果；
   * 没拿到结果的重试沿用原编号。[paymentId] 为空取本次编号。
   */
  fun settleBarBill(
    billId: String,
    settlementAmountCent: Long,
    paymentChannel: String,
    paymentId: String?,
    posTransactionNo: String? = null,
    memberPhone: String? = null,
  ): BarBillRecord {
    requireOnline()
    val content = BarBillSettleRequest(
      idempotencyKey = "",
      paymentId = paymentId,
      settlementAmountCent = settlementAmountCent,
      paymentChannel = paymentChannel,
      posTransactionNo = posTransactionNo,
      memberPhone = memberPhone,
    )
    val bill = operationKeys.submit("bar-settle", billId to content, "bar-settle") { key ->
      api.settleBarBill(billId, content.copy(idempotencyKey = key, paymentId = paymentId ?: key)) to api.lastReplayedNotice.get()
    }
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.bar.bill.settled",
        summary = "酒吧终端账单结算",
        payload = mapOf("billId" to billId, "settlementStatus" to (bill.settlementStatus ?: "")),
        occurredAt = nowIso(),
      ),
    )
    return bill
  }

  // -------------------------------------------------------------------------
  // 员工设备凭证：换机绑定 -> 主管批准换机 -> 完整性上报。
  // -------------------------------------------------------------------------
  fun bindStaffDeviceCredential(
    staffProfileId: String,
    devicePublicKey: String,
    deviceFingerprintHash: String,
  ): StaffDeviceCredentialRecord {
    requireOnline()
    val record = api.bindStaffDeviceCredential(
      StaffDeviceBindRequest(
        idempotencyKey = stableIdempotencyKey("staff-device-bind", staffProfileId, deviceFingerprintHash),
        staffProfileId = staffProfileId,
        devicePublicKey = devicePublicKey,
        deviceFingerprintHash = deviceFingerprintHash,
      ),
    )
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.staff_device.bound",
        summary = "员工设备凭证绑定",
        payload = mapOf("credentialId" to record.id, "bindStatus" to record.bindStatus),
        occurredAt = nowIso(),
      ),
    )
    return record
  }

  fun approveStaffDeviceRebind(credentialId: String): StaffDeviceCredentialRecord {
    requireOnline()
    val record = api.approveStaffDeviceRebind(
      credentialId,
      StaffDeviceRebindDecisionRequest(
        idempotencyKey = stableIdempotencyKey("staff-device-approve-rebind", credentialId),
      ),
    )
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.staff_device.rebind_approved",
        summary = "员工设备换机已批准",
        payload = mapOf("credentialId" to credentialId, "bindStatus" to record.bindStatus),
        occurredAt = nowIso(),
      ),
    )
    return record
  }

  /** 第十八批 BB 段 266-R2（PGM:586）：私人手机按登录人上报本机完整性；服务端取本人生效中的凭证，非 trusted 即吊销。 */
  fun reportStaffDeviceIntegrity(integrityStatus: String): StaffDeviceCredentialRecord {
    requireOnline()
    val record = api.reportStaffDeviceIntegrity(
      StaffDeviceIntegrityReportRequest(
        idempotencyKey = stableIdempotencyKey("staff-device-integrity", integrityStatus),
        integrityStatus = integrityStatus,
      ),
    )
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.staff_device.integrity_reported",
        summary = "员工设备完整性上报",
        payload = mapOf("integrityStatus" to (record.integrityStatus ?: integrityStatus)),
        occurredAt = nowIso(),
      ),
    )
    return record
  }

  // -------------------------------------------------------------------------
  // 票务核销冲正：对已核销记录冲正（撤销）。
  // -------------------------------------------------------------------------
  fun reverseVerification(verificationId: String, reason: String): VerificationResponse {
    requireOnline()
    val response = api.reverseVerification(
      verificationId,
      VerificationReverseRequest(
        idempotencyKey = stableIdempotencyKey("verification-reverse", verificationId),
        reason = reason,
      ),
    )
    store.addEvent(
      TerminalEvent(
        eventType = "terminal.verification.reversed",
        summary = "票务核销冲正完成",
        payload = mapOf("verificationId" to verificationId, "status" to response.status, "reason" to reason),
        occurredAt = nowIso(),
      ),
    )
    return response
  }

  private fun requireOnline() {
    check(networkOnline) { "terminal network is offline" }
  }

  private fun returnIdempotencyKey(deviceCode: String, reason: String?): String =
    stableIdempotencyKey(
      "return-unbind-compatible",
      deviceCode,
      reason ?: "no_reason",
    )

  private fun stableIdempotencyKey(prefix: String, vararg parts: String): String {
    val raw = (listOf(prefix) + parts.toList()).joinToString("|")
    val compact = parts.joinToString("_") { sanitizeKeyPart(it) }.ifBlank { "none" }
    val hash = raw.hashCode().toString().replace("-", "n")
    return "android_${sanitizeKeyPart(prefix)}_${compact.take(80)}_$hash".take(128)
  }

  private fun sanitizeKeyPart(value: String): String =
    value.replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_').ifBlank { "none" }

  private fun newClientTaskId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
}

private const val WORK_PHONE = "staff_work_phone"
