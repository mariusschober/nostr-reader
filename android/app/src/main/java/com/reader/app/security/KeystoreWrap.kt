package com.reader.app.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The stored channel key can never be opened again. Every other failure may pass. */
class ChannelKeyLostException(cause: Throwable) : Exception("Channel key cannot be opened any more", cause)

/**
 * Wraps secp256k1 channel private keys with a Keystore AES-256-GCM key.
 * Only ciphertext + nonce touch app-private prefs (excluded from backup).
 */
open class KeystoreWrap(ctx: Context) {
  private val appCtx = ctx.applicationContext
  private val prefs: SharedPreferences =
    appCtx.getSharedPreferences("reader_keys", Context.MODE_PRIVATE)
  private val alias = "reader-channel-wrap"

  private fun existingKey(): SecretKey? =
    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as? SecretKey

  /** Only for sealing. A new key under the same alias makes every channel sealed before unreadable. */
  private fun keyForSealing(): SecretKey {
    existingKey()?.let { return it }
    if (prefs.all.keys.any { it.startsWith("ch_") }) repeat(3) {
      Thread.sleep(200)
      existingKey()?.let { return it }
    }
    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    gen.init(
      KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .setRandomizedEncryptionRequired(true)
        .build(),
    )
    return gen.generateKey()
  }

  open fun sealChannelKey(channelId: String, seckey: ByteArray) {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, keyForSealing())
    val ct = cipher.doFinal(seckey)
    check(
      prefs.edit()
        .putString("ch_$channelId", Base64.encodeToString(ct, Base64.NO_WRAP))
        .putString("iv_$channelId", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
        .commit(),
    ) { "failed to persist wrapped channel key" }
  }

  /**
   * The channel key, or null when none is stored. Throws [ChannelKeyLostException] when it is gone for
   * good; anything else thrown means that the key store did not answer properly this time.
   */
  open fun openChannelKey(channelId: String): ByteArray? {
    val ctB64 = prefs.getString("ch_$channelId", null) ?: return null
    val ivB64 = prefs.getString("iv_$channelId", null) ?: return null
    val key = existingKey() ?: throw java.security.KeyStoreException("wrapping key is not available")
    try {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
      return cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP))
    } catch (error: javax.crypto.AEADBadTagException) { throw ChannelKeyLostException(error) }
    catch (error: android.security.keystore.KeyPermanentlyInvalidatedException) { throw ChannelKeyLostException(error) }
  }

  open fun deleteChannelKey(channelId: String) {
    prefs.edit().remove("ch_$channelId").remove("iv_$channelId").commit()
  }
}
