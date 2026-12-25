package com.complex.terminal

// 文件版本：V0.01

import kotlin.test.Test
import kotlin.test.assertEquals

/** 第 1344 条 1344-R1（PGM:287「凡是展示给人看的文字一律中文」，系统内部标识符不上屏）：屏上文字由名称生成，没有名称写「未命名」、不拿编号顶替。 */
class ShownNamesTest {
  private val json = TerminalApiClient("http://127.0.0.1:1").json

  @Test
  fun shiftShowsPointAndProjectNames() {
    val row = json.decodeFromString<StaffShiftRow>("""{"id":"s1","point_space_ids":["space_1","space_2"],"point_space_names":["一号卡座",null],
      "night_duty_project_id":"prj_1","night_duty_project_name":"城东综合体"}""")

    assertEquals("点位：一号卡座、未命名\n夜班值班职责：城东综合体", shiftPlaceText(row))
    assertEquals("点位：未命名、未命名\n夜班值班职责：未命名", shiftPlaceText(row.copy(pointSpaceNames = null, nightDutyProjectName = null)))
    assertEquals("点位：未指定", shiftPlaceText(StaffShiftRow(id = "s2")))
  }

  @Test
  fun barTableAndKioskNamesReplaceTheirIds() {
    val table = json.decodeFromString<BarTableAvailabilityRow>("""{"id":"tbl_1","bar_id":"bar_1","bar_name":"蓝调酒吧","table_code":"A1"}""")

    assertEquals("蓝调酒吧", barShownName(listOf(table), "bar_1"))
    assertEquals("A1", tableShownName(table))
    assertEquals("未命名", barShownName(listOf(table.copy(barName = null)), "bar_1"))
    assertEquals("未命名", tableShownName(table.copy(tableCode = null)))
    assertEquals("蓝调酒吧", json.decodeFromString<KioskConfig>("""{"merchant_id":"bar_1","merchant_name":"蓝调酒吧"}""").merchantName)
  }

  @Test
  fun maintenanceRecordShowsProjectAndDeviceNames() {
    val record = AmusementMaintenanceRecord(id = "m1", projectId = "prj_1", deviceId = "CAR-3", engineerName = "张工")
    val projects = listOf(AmusementProject("prj_1", "碰碰车"))
    val devices = listOf(AmusementDevice("dev_3", "CAR-3", "三号车"))

    assertEquals("项目 碰碰车　设备 三号车", maintenanceTargetText(record, projects, devices))
    assertEquals("项目 碰碰车　整个项目", maintenanceTargetText(record.copy(deviceId = null), projects, devices))
    assertEquals("项目 未命名　设备 未命名", maintenanceTargetText(record, emptyList(), emptyList()))
  }
}
