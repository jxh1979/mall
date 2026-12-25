package com.complex.terminal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class InMemoryLocalStoreTest {
  @Test
  fun clearSensitiveDataClearsSessionButKeepsBinding() {
    val store = InMemoryLocalStore()
    store.saveSession(TerminalSession("token", "staff-1", "admin160"))
    store.saveBinding(DeviceBinding(id = "device-1", deviceCode = "D-1", status = "bound"))

    assertNotNull(store.session)
    store.clearSensitiveData()

    assertEquals(null, store.session)
    // 第 856 条 856-R1：退出登录不清设备绑定，下一位登录照样能检票。
    assertEquals("bound", store.binding?.status)
  }
}
