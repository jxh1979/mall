package com.complex.terminal

// 文件版本：V0.02

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.content.SharedPreferences
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PublicKey
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 员工设备凭证的真实设备身份（1.9）：EC P-256 密钥对存于 AndroidKeyStore，私钥硬件保护不可导出；
 * 绑定上报公钥（Base64 X.509 DER）与设备指纹哈希（SHA-256(公钥DER) 十六进制）。
 * 首次调用自动生成、之后复用同一别名，取代此前的 PLACEHOLDER 占位值。
 */
object DeviceKeystore {
  private const val ANDROID_KEYSTORE = "AndroidKeyStore"
  private const val KEY_ALIAS = "complex_terminal_device_key"
  private const val STORE_KEY_ALIAS = "complex_terminal_store_key"
  private const val STORE_CIPHER = "AES/GCM/NoPadding"
  private const val IV_BYTES = 12

  /** 设备公钥 Base64(X.509 DER)。 */
  fun devicePublicKeyBase64(): String =
    Base64.encodeToString(ensurePublicKey().encoded, Base64.NO_WRAP)

  fun sign(bytes: ByteArray): String {
    ensurePublicKey()
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val key = keyStore.getKey(KEY_ALIAS, null) as java.security.PrivateKey
    val signature = java.security.Signature.getInstance("SHA256withECDSA").run {
      initSign(key); update(bytes); sign()
    }
    return Base64.encodeToString(signature, Base64.NO_WRAP)
  }

  /** 设备指纹哈希 = SHA-256(公钥 X.509 DER) 十六进制。 */
  fun deviceFingerprintHash(): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(ensurePublicKey().encoded)
    return digest.joinToString("") { "%02x".format(it) }
  }

  /** 第 856 条 856-R1：本机保存的登录与绑定用密钥库里不可导出的 AES 密钥加密，存下的是 Base64(随机初始向量＋密文)。 */
  fun encrypt(text: String): String {
    val cipher = Cipher.getInstance(STORE_CIPHER).apply { init(Cipher.ENCRYPT_MODE, storeKey()) }
    return Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
  }

  fun decrypt(stored: String): String {
    val bytes = Base64.decode(stored, Base64.NO_WRAP)
    val cipher = Cipher.getInstance(STORE_CIPHER).apply { init(Cipher.DECRYPT_MODE, storeKey(), GCMParameterSpec(128, bytes, 0, IV_BYTES)) }
    return String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
  }

  private fun storeKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    (keyStore.getKey(STORE_KEY_ALIAS, null) as? SecretKey)?.let { return it }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
      init(KeyGenParameterSpec.Builder(STORE_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
      generateKey()
    }
  }

  private fun ensurePublicKey(): PublicKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    keyStore.getCertificate(KEY_ALIAS)?.publicKey?.let { return it }
    val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
    generator.initialize(
      KeyGenParameterSpec.Builder(
        KEY_ALIAS,
        KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
      )
        .setDigests(KeyProperties.DIGEST_SHA256)
        .build(),
    )
    return generator.generateKeyPair().public
  }
}

/** 856-R1：[LocalVault] 的安卓实现——加密后存本应用私有存储；加不了密就不落盘（只在内存里），解不开当没有保存过。 */
class EncryptedVault(private val prefs: SharedPreferences) : LocalVault {
  override fun read(key: String): String? = prefs.getString(key, null)?.let { runCatching { DeviceKeystore.decrypt(it) }.getOrNull() }

  override fun write(key: String, value: String?) =
    prefs.edit().putString(key, value?.let { runCatching { DeviceKeystore.encrypt(it) }.getOrNull() }).apply()
}
