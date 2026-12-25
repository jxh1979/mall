package com.complex.terminal

import java.time.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/** 第 856 条 856-R1：本机保存登录与设备绑定的读写口，值为空即删；安卓接系统密钥库加密的存储，不给就只在内存里。 */
interface LocalVault {
  fun read(key: String): String?
  fun write(key: String, value: String?)
}

/** 登录与设备绑定写进 [vault]、重启时读回（856-R1）；本地事件只在内存里。 */
class InMemoryLocalStore(private val vault: LocalVault? = null) {
  private val json = Json { ignoreUnknownKeys = true }

  var session: TerminalSession? = load(SESSION, TerminalSession.serializer())
    private set

  var binding: DeviceBinding? = load(BINDING, DeviceBinding.serializer())
    private set

  private val events = mutableListOf<TerminalEvent>()

  fun saveSession(value: TerminalSession) {
    session = value
    vault?.write(SESSION, json.encodeToString(TerminalSession.serializer(), value))
  }

  fun saveBinding(value: DeviceBinding) {
    binding = value
    vault?.write(BINDING, json.encodeToString(DeviceBinding.serializer(), value))
  }

  fun addEvent(event: TerminalEvent) {
    events += event
  }

  fun pendingEvents(): List<TerminalEvent> = events.toList()

  fun clearEvents() {
    events.clear()
  }

  /** 退出登录：清登录与本地事件，不清设备绑定（856-R1「下班打卡、交还手机时退出登录，不清设备绑定」）。 */
  fun clearSensitiveData() {
    session = null
    vault?.write(SESSION, null)
    events.clear()
  }

  /** 读不出（换了密钥、内容损坏）当没有保存过，重新登录或绑定即可。 */
  private fun <T> load(key: String, serializer: KSerializer<T>): T? =
    vault?.read(key)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }

  private companion object {
    const val SESSION = "session"
    const val BINDING = "binding"
  }
}

fun nowIso(): String = Instant.now().toString()
