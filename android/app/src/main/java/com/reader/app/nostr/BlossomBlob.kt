package com.reader.app.nostr

import com.reader.app.core.ReaderCore
import kotlinx.serialization.Serializable
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class EncryptedBlobDescriptor(
  val protocol: String = BlossomBlob.PROTOCOL,
  val sha256: String,
  val keyHex: String,
  val nonceHex: String,
  val mime: String,
  val ciphertextBytes: Int,
  val plaintextBytes: Int,
  val url: String? = null,
)

/**
 * Cross-runtime Blossom (BUD-01/02) AES-256-GCM encrypted blob codec.
 * Wire-compatible with chrome/src/nostr/blossom.ts for private offline images and large assets.
 */
object BlossomBlob {
  const val PROTOCOL = "reader-blossom/1"
  const val AUTH_KIND = 24242
  const val MAX_BLOB_BYTES = 16 * 1024 * 1024
  private val hex32 = Regex("^[0-9a-f]{64}$")
  private val hex12 = Regex("^[0-9a-f]{24}$")
  private val random = SecureRandom()

  private fun aadFor(mime: String): ByteArray = "$PROTOCOL|$mime".toByteArray(Charsets.UTF_8)

  fun encrypt(plaintext: ByteArray, mime: String): Pair<ByteArray, EncryptedBlobDescriptor> {
    require(plaintext.isNotEmpty() && plaintext.size <= MAX_BLOB_BYTES) { "blob size out of bounds" }
    require(mime.isNotEmpty() && mime.length <= 128) { "invalid blob mime" }
    val key = ByteArray(32).also(random::nextBytes)
    val nonce = ByteArray(12).also(random::nextBytes)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD(aadFor(mime))
    val ciphertext = cipher.doFinal(plaintext)
    val hashHex = ReaderCore.sha256Hex(ciphertext)
    return ciphertext to EncryptedBlobDescriptor(
      protocol = PROTOCOL,
      sha256 = hashHex,
      keyHex = Secp256k1.bytesToHex(key),
      nonceHex = Secp256k1.bytesToHex(nonce),
      mime = mime,
      ciphertextBytes = ciphertext.size,
      plaintextBytes = plaintext.size,
    )
  }

  fun decrypt(ciphertext: ByteArray, descriptor: EncryptedBlobDescriptor): ByteArray {
    require(descriptor.protocol == PROTOCOL) { "unsupported blob protocol" }
    require(ciphertext.size == descriptor.ciphertextBytes && ciphertext.size <= MAX_BLOB_BYTES + 32) {
      "ciphertext size mismatch"
    }
    require(hex32.matches(descriptor.sha256) && hex32.matches(descriptor.keyHex) && hex12.matches(descriptor.nonceHex)) {
      "invalid blob descriptor hex"
    }
    require(ReaderCore.sha256Hex(ciphertext) == descriptor.sha256) { "ciphertext sha256 mismatch" }
    val key = Secp256k1.hexToBytes(descriptor.keyHex)
    val nonce = Secp256k1.hexToBytes(descriptor.nonceHex)
    val plaintext = try {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
      cipher.updateAAD(aadFor(descriptor.mime))
      cipher.doFinal(ciphertext)
    } catch (_: AEADBadTagException) {
      throw IllegalArgumentException("blob authentication failed")
    }
    require(plaintext.size == descriptor.plaintextBytes) { "plaintext size mismatch" }
    return plaintext
  }

  fun buildUploadAuth(ciphertextSha256: String, seckey: ByteArray, nowSecs: Long = System.currentTimeMillis() / 1000): NostrEvent {
    require(hex32.matches(ciphertextSha256)) { "invalid sha256" }
    val pubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(seckey))
    return NostrCodec.signEvent(
      pubkey = pubkey,
      createdAt = nowSecs,
      kind = AUTH_KIND,
      tags = listOf(
        listOf("t", "upload"),
        listOf("x", ciphertextSha256),
        listOf("expiration", (nowSecs + 300).toString()),
      ),
      content = "Upload encrypted Reader asset",
      seckey = seckey,
    )
  }
}
