package com.complex.terminal

// 文件版本：V0.01

/** 第 1344 条 1344-R1（PGM:287「凡是展示给人看的文字一律中文」）：屏上写名称，几个里取第一个有值的；都没有写「未命名」，不拿内部编号顶替。 */
fun shownName(vararg names: String?): String = names.firstOrNull { !it.isNullOrBlank() } ?: "未命名"

/** 酒吧名称取自桌台列表（该酒吧任一桌台上都带）。 */
fun barShownName(tables: List<BarTableAvailabilityRow>, barId: String?): String =
  shownName(tables.firstOrNull { it.barId == barId && !it.barName.isNullOrBlank() }?.barName)

fun tableShownName(table: BarTableAvailabilityRow?): String = shownName(table?.tableName, table?.tableCode)

/** 我的班次：点位与夜班值班所在综合体。 */
fun shiftPlaceText(shift: StaffShiftRow): String =
  "点位：" + (shift.pointSpaceIds?.takeIf { it.isNotEmpty() }?.indices?.joinToString("、") { shownName(shift.pointSpaceNames?.getOrNull(it)) } ?: "未指定") +
    (shift.nightDutyProjectId?.let { "\n夜班值班职责：${shownName(shift.nightDutyProjectName)}" } ?: "")

/** 待确认的检修记录：项目与设备；记录里的设备填的是设备编号（[AmusementDevice.deviceCode]），没填是整个项目。 */
fun maintenanceTargetText(record: AmusementMaintenanceRecord, projects: List<AmusementProject>, devices: List<AmusementDevice>): String =
  "项目 ${shownName(projects.firstOrNull { it.id == record.projectId }?.projectName)}　" +
    (record.deviceId?.let { id -> "设备 ${shownName(devices.firstOrNull { it.deviceCode == id || it.id == id }?.name)}" } ?: "整个项目")
