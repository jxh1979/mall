package com.complex.terminal

// 文件版本：V0.01

/**
 * 第十八批 CV 段第 444 条 444-R3（BSM:1272「记录巡检、暂停、关闭、故障、超容和游客争议。」；BSM:1268「通过触摸屏一体机展示游乐设施开放、排队、容量、暂停、故障和维护状态。」；
 * 契约 createAmusementIncident 等四个操作的终端只许工作手机）：工作手机游乐事故 / 故障登记与处理。上方列本商户的事故与设备故障（超容由系统登记，不在本屏），
 * 点选一条可「处理」（处理中、待外部、已处理，填处理说明）或「关闭」（填处理结果，二次确认）；下方「登记」：选游乐项目、类型（事故或设备故障），选设备
 * （传设备码；设备故障必选，事故可选、只作关联记录），事故选严重度（提醒、警告、阻断、重大），设备故障不分级、不出严重度；填标题、经过说明，可附照片（选填，
 * 系统选取器只收照片、可多张）；发生时刻默认登记当时（不填不发），可改早到实际发生时刻（第十八批裁决 97⑪⑫⑬）；渠道固定工作手机，每次提交用新的请求编号。
 * 第十八批裁决 97⑩⑮：设备列表首行「整个项目」（没登记设备的项目也有），选中即不带设备码；选中一条设备故障可「改登记设备」（改到本项目另一台或整个项目，
 * 理由取处理说明）。服务端的拒绝文案原样显示。
 */
internal fun MainActivity.showAmusementIncidents(notice: String? = null) {
  val severities = listOf("low", "medium", "high", "critical")
  val targets = listOf("processing", "pending_external", "resolved")
  var projectId: String? = null
  var deviceCode: String? = null
  var wholeProject = false
  var selected: AmusementIncident? = null
  val status = statusText(notice ?: "正在读取游乐事故与故障…")
  val list = rowsContainer()
  val picked = statusText("未选中事件")
  val target = enumSpinner(targets.map(::amusementIncidentStatusZh))
  val note = editText("处理说明")
  val resolution = editText("处理结果（关闭时必填）")
  val projects = rowsContainer()
  val type = enumSpinner(listOf("事故", "设备故障"))
  val devices = rowsContainer()
  val severityLabel = statusText("严重度")
  val severity = enumSpinner(severities.map(::amusementSeverityZh))
  val headline = editText("标题")
  val description = editText("经过说明")
  val occurredDate = editText("发生日期（如 2026-12-04）").apply { setText(java.time.LocalDate.now().toString()) }
  val occurredTime = editText("发生时刻（如 14:00；不填取登记当时）")
  val photos = mutableListOf<String>()
  val photoText = statusText("尚未附照片")
  type.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
    override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
      val shown = if (position == 1) android.view.View.GONE else android.view.View.VISIBLE
      severityLabel.visibility = shown
      severity.visibility = shown
    }
    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
  }

  fun loadDevices(pid: String) {
    deviceCode = null
    wholeProject = false
    runBackground(
      action = { api.listAmusementDevices(pid) },
      onSuccess = { rows ->
        fillSelectableRows(devices, listOf<Pair<String, () -> Unit>>("整个项目" to { wholeProject = true; deviceCode = null }) +
          rows.map { d -> (d.deviceCode + (d.name?.let { "（$it）" } ?: "")) to { wholeProject = false; deviceCode = d.deviceCode } }, "该项目没有登记设备")
      },
      onError = { status.text = "设备读取失败：${friendly(it)}" },
    )
  }

  runBackground(
    action = { api.listAmusementIncidents().filter { it.incidentType == "accident" || it.incidentType == "fault" } to api.listAmusementProjects() },
    onSuccess = { (rows, projectRows) ->
      if (notice == null) status.text = "共 ${rows.size} 条事故与故障"
      fillSelectableRows(list, rows.map { r ->
        val level = if (r.incidentType == "accident") "${amusementSeverityZh(r.severity)}｜" else ""
        val where = if (r.incidentType == "fault") "｜${r.deviceId ?: "整个项目"}" else ""
        "${amusementIncidentTypeZh(r.incidentType)}$where｜$level${amusementIncidentStatusZh(r.status)}｜${r.title}　${localTimeZh(r.occurredAt)}" to {
          selected = r
          picked.text = "已选中：${r.title}（${amusementIncidentStatusZh(r.status)}）"
        }
      }, "暂无事故与故障")
      fillSelectableRows(projects, projectRows.map { p -> (p.projectName ?: p.id) to { projectId = p.id; loadDevices(p.id) } }, "暂无游乐项目")
    },
    onError = { status.text = "读取失败：${friendly(it)}" },
  )

  val process = button("处理") {
    val row = selected ?: run { status.text = "请先在上方选中一条事件"; return@button }
    val text = note.text.toString().trim()
    if (text.isEmpty()) { status.text = "请填写处理说明"; return@button }
    status.text = "正在提交处理…"
    runBackground(
      action = {
        api.addAmusementIncidentAction(row.id, AmusementIncidentActionRequest(java.util.UUID.randomUUID().toString(),
          targets[target.selectedItemPosition], text))
      },
      onSuccess = { showAmusementIncidents("已更新为「${amusementIncidentStatusZh(it.status)}」：${it.title}") },
      onError = { status.text = "处理失败：${friendly(it)}" },
    )
  }
  val close = button("关闭") {
    val row = selected ?: run { status.text = "请先在上方选中一条事件"; return@button }
    val result = resolution.text.toString().trim()
    if (result.isEmpty()) { status.text = "请填写处理结果"; return@button }
    android.app.AlertDialog.Builder(this)
      .setTitle("关闭事件")
      .setMessage("关闭「${row.title}」后不能再处理。处理结果：$result")
      .setPositiveButton("确定") { _, _ ->
        status.text = "正在关闭…"
        runBackground(
          action = {
            api.closeAmusementIncident(row.id, AmusementIncidentCloseRequest(java.util.UUID.randomUUID().toString(), result,
              note.text.toString().trim().ifEmpty { null }))
          },
          onSuccess = { showAmusementIncidents("已关闭：${it.title}") },
          onError = { status.text = "关闭失败：${friendly(it)}" },
        )
      }
      .setNegativeButton("取消", null)
      .show()
  }
  val changeDevice = button("改登记设备") {
    val row = selected ?: run { status.text = "请先在上方选中一条事件"; return@button }
    if (row.incidentType != "fault") { status.text = "只有设备故障能改登记设备"; return@button }
    val reason = note.text.toString().trim()
    if (reason.isEmpty()) { status.text = "请在处理说明里填写修改理由"; return@button }
    runBackground(
      action = { api.listAmusementDevices(row.projectId) },
      onSuccess = { rows ->
        val codes = listOf<String?>(null) + rows.map { it.deviceCode }
        val labels = listOf("整个项目") + rows.map { d -> d.deviceCode + (d.name?.let { "（$it）" } ?: "") }
        android.app.AlertDialog.Builder(this)
          .setTitle("改登记设备")
          .setItems(labels.toTypedArray()) { _, which ->
            status.text = "正在修改登记设备…"
            runBackground(
              action = {
                api.changeAmusementIncidentDevice(row.id, AmusementIncidentDeviceChangeRequest(java.util.UUID.randomUUID().toString(), codes[which], reason))
              },
              onSuccess = { showAmusementIncidents("已改登记设备：${it.title}（${it.deviceId ?: "整个项目"}）") },
              onError = { status.text = "修改失败：${friendly(it)}" },
            )
          }
          .setNegativeButton("取消", null)
          .show()
      },
      onError = { status.text = "设备读取失败：${friendly(it)}" },
    )
  }
  val pick = button("拍照附证据（选填）") {
    evidencePickResult = { uris ->
      if (uris.isEmpty()) {
        status.text = "未选择照片"
      } else {
        val start = photos.size
        status.text = "正在上传照片…"
        runBackground(
          action = {
            uris.mapIndexed { index, uri ->
              val ext = evidenceExtension(uri)
              val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("读不到所选照片")
              api.uploadEvidence("incident_${start + index + 1}" + (if (ext.isEmpty()) "" else ".$ext"), bytes, "amusement_incident").id
            }
          },
          onSuccess = { ids -> photos += ids; photoText.text = "已附照片 ${photos.size} 张"; status.text = "照片已上传" },
          onError = { status.text = "照片上传失败：${friendly(it)}" },
        )
      }
    }
    startActivityForResult(android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).apply {
      setType("image/*")
      addCategory(android.content.Intent.CATEGORY_OPENABLE)
      putExtra(android.content.Intent.EXTRA_MIME_TYPES, arrayOf("image/*"))
      putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true)
    }, TRACE_EVIDENCE_REQUEST)
  }
  val submit = button("登记") {
    val pid = projectId ?: run { status.text = "请先选择游乐项目"; return@button }
    val fault = type.selectedItemPosition == 1
    val code = deviceCode
    if (fault && code == null && !wholeProject) { status.text = "设备故障请先选择设备或整个项目"; return@button }
    val head = headline.text.toString().trim()
    val body = description.text.toString().trim()
    if (head.isEmpty() || body.isEmpty()) { status.text = "请填写标题和经过说明"; return@button }
    val day = occurredDate.text.toString().trim()
    val clock = occurredTime.text.toString().trim()
    if (clock.isEmpty() && day != java.time.LocalDate.now().toString()) { status.text = "改了发生日期请填写发生时刻"; return@button }
    val occurred = if (clock.isEmpty()) null
      else (localInstantOf(day, clock) ?: run { status.text = "请按格式填写发生日期和时刻（如 2026-12-04 和 14:00）"; return@button })
    status.text = "正在登记…"
    runBackground(
      action = {
        api.createAmusementIncident(AmusementIncidentCreateRequest(java.util.UUID.randomUUID().toString(), pid, if (fault) "fault" else "accident",
          code, if (fault) null else severities[severity.selectedItemPosition], head, body, occurredAt = occurred,
          evidenceAttachmentIds = photos.toList()))
      },
      onSuccess = { showAmusementIncidents("已登记：${amusementIncidentTypeZh(it.incidentType)}「${it.title}」") },
      onError = { status.text = "登记失败：${friendly(it)}" },
    )
  }
  setContentView(screen(title = "游乐事故 / 故障登记", children = listOf(status, statusText("本商户事故与故障（点选一条可处理或关闭）"), list, picked,
    statusText("处理为"), target, note, process, resolution, close, changeDevice, statusText("—— 登记 ——"), statusText("游乐项目"), projects,
    statusText("类型"), type, statusText("设备（设备故障选设备或整个项目，事故可选）"), devices, severityLabel, severity, headline, description, occurredDate, occurredTime,
    pick, photoText, submit, backButton())))
}
