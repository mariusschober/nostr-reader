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

  /** Validates and normalizes a Blossom server base URL (HTTPS origin only, no credentials/query). */
  fun normalizeServerUrl(raw: String): String {
    val uri = java.net.URI(raw.trim())
    require(uri.scheme.equals("https", ignoreCase = true)) { "blossom server must use https" }
    require(uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
      "blossom server url must be a clean origin"
    }
    val host = uri.host?.lowercase(java.util.Locale.ROOT) ?: throw IllegalArgumentException("missing blossom host")
    require(host != "localhost" && !host.endsWith(".local")) { "blossom server host is prohibited" }
    val portPart = if (uri.port != -1 && uri.port != 443) ":${uri.port}" else ""
    val path = (uri.rawPath ?: "").trimEnd('/')
    return "https://$host$portPart$path"
  }
}

/**
 * SSRF-guarded Blossom (BUD-01/02) HTTP client with optional encrypted ciphertext disk cache.
 * Plaintext assets are decrypted on demand; only verified ciphertext is ever persisted on disk.
 */
class BlossomClient internal constructor(
  private val http: okhttp3.OkHttpClient,
  private val cacheDir: java.io.File? = null,
  private val allowInsecureForTest: Boolean = false,
) {
  constructor(cacheDir: java.io.File? = null) : this(guardedHttp, cacheDir, false)

  companion object {
    private val guardedHttp = okhttp3.OkHttpClient.Builder()
      .proxy(java.net.Proxy.NO_PROXY)
      .followRedirects(false)
      .followSslRedirects(false)
      .dns(object : okhttp3.Dns {
        override fun lookup(hostname: String): List<java.net.InetAddress> {
          val addresses = RelayDns.lookup(hostname).toList()
          if (addresses.isEmpty() || addresses.any(PairingProtocol::isProhibitedAddress)) {
            throw java.net.UnknownHostException("blossom host resolved to a prohibited network")
          }
          return addresses
        }
      })
      .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
      .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
      .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
      .build()
  }

  private fun baseUrl(raw: String): String =
    if (allowInsecureForTest) raw.trim().trimEnd('/') else BlossomBlob.normalizeServerUrl(raw)

  fun upload(serverUrl: String, plaintext: ByteArray, mime: String, seckey: ByteArray): EncryptedBlobDescriptor {
    val base = baseUrl(serverUrl)
    val (ciphertext, descriptor) = BlossomBlob.encrypt(plaintext, mime)
    val auth = BlossomBlob.buildUploadAuth(descriptor.sha256, seckey)
    val authB64 = java.util.Base64.getEncoder().encodeToString(auth.toJson().toByteArray(Charsets.UTF_8))
    val req = okhttp3.Request.Builder()
      .url("$base/upload")
      .header("Authorization", "Nostr $authB64")
      .put(okhttp3.RequestBody.Companion.run { ciphertext.toRequestBody(okhttp3.MediaType.Companion.run { "application/octet-stream".toMediaType() }) })
      .build()
    http.newCall(req).execute().use { resp ->
      if (!resp.isSuccessful) throw java.io.IOException("blossom upload failed (HTTP ${resp.code})")
    }
    writeCache(descriptor.sha256, ciphertext)
    return descriptor.copy(url = "$base/${descriptor.sha256}")
  }

  fun fetchAndDecrypt(descriptor: EncryptedBlobDescriptor, fallbackServerUrl: String? = null): ByteArray {
    readCache(descriptor.sha256)?.let { cached ->
      runCatching { return BlossomBlob.decrypt(cached, descriptor) }
    }
    val targetUrl = when {
      !descriptor.url.isNullOrBlank() -> {
        if (!allowInsecureForTest) {
          val uri = java.net.URI(descriptor.url)
          require(uri.scheme.equals("https", ignoreCase = true)) { "blossom blob url must use https" }
        }
        descriptor.url
      }
      !fallbackServerUrl.isNullOrBlank() -> "${baseUrl(fallbackServerUrl)}/${descriptor.sha256}"
      else -> throw IllegalArgumentException("missing blossom blob url")
    }
    val req = okhttp3.Request.Builder().url(targetUrl).get().build()
    val ciphertext = http.newCall(req).execute().use { resp ->
      if (!resp.isSuccessful) throw java.io.IOException("blossom fetch failed (HTTP ${resp.code})")
      val body = resp.body ?: throw java.io.IOException("empty blossom response")
      val out = java.io.ByteArrayOutputStream()
      val buf = ByteArray(32 * 1024)
      var total = 0
      val limit = BlossomBlob.MAX_BLOB_BYTES + 32
      body.byteStream().use { input ->
        while (true) {
          val n = input.read(buf)
          if (n < 0) break
          total += n
          require(total <= limit) { "blossom blob exceeds size budget" }
          out.write(buf, 0, n)
        }
      }
      out.toByteArray()
    }
    val plaintext = BlossomBlob.decrypt(ciphertext, descriptor)
    writeCache(descriptor.sha256, ciphertext)
    return plaintext
  }

  private fun cacheFile(sha256: String): java.io.File? {
    val dir = cacheDir ?: return null
    if (!Regex("^[0-9a-f]{64}$").matches(sha256)) return null
    return java.io.File(dir, "$sha256.bin")
  }

  private fun readCache(sha256: String): ByteArray? =
    cacheFile(sha256)?.takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }

  private fun writeCache(sha256: String, ciphertext: ByteArray) {
    val target = cacheFile(sha256) ?: return
    runCatching {
      target.parentFile?.mkdirs()
      val tmp = java.io.File(target.parentFile, "$sha256.tmp")
      tmp.writeBytes(ciphertext)
      if (!tmp.renameTo(target)) {
        target.writeBytes(ciphertext)
        tmp.delete()
      }
    }
  }
}

