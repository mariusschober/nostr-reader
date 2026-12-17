package com.reader.app

import com.reader.app.nostr.BlossomBlob
import com.reader.app.nostr.NostrCodec
import com.reader.app.nostr.Secp256k1
import org.junit.Assert.*
import org.junit.Test

class BlossomBlobTest {
  @Test fun encryptAndDecryptRoundTripsAndVerifiesIntegrity() {
    val payload = "private offline image bytes".toByteArray(Charsets.UTF_8)
    val (ciphertext, descriptor) = BlossomBlob.encrypt(payload, "image/webp")
    assertEquals(64, descriptor.sha256.length)
    assertArrayEquals(payload, BlossomBlob.decrypt(ciphertext, descriptor))

    val tampered = ciphertext.copyOf()
    tampered[0] = (tampered[0].toInt() xor 0xFF).toByte()
    try {
      BlossomBlob.decrypt(tampered, descriptor)
      fail("tampered ciphertext must fail sha256 check")
    } catch (_: IllegalArgumentException) {}

    try {
      BlossomBlob.decrypt(ciphertext, descriptor.copy(mime = "image/jpeg"))
      fail("mismatched mime AAD must fail GCM tag")
    } catch (_: IllegalArgumentException) {}
  }

  @Test fun buildUploadAuthProducesValidBud02Event() {
    val key = Secp256k1.randomPrivateKey()
    val sha = "b".repeat(64)
    val auth = BlossomBlob.buildUploadAuth(sha, key, 1_770_000_000L)
    assertEquals(BlossomBlob.AUTH_KIND, auth.kind)
    assertTrue(NostrCodec.verifyEvent(auth))
    assertTrue(auth.tags.contains(listOf("t", "upload")))
    assertTrue(auth.tags.contains(listOf("x", sha)))
  }

  @Test fun blossomClientUploadsFetchesAndServesFromEncryptedDiskCache() {
    assertEquals("https://blossom.example.com", BlossomBlob.normalizeServerUrl("https://blossom.example.com/"))
    try {
      BlossomBlob.normalizeServerUrl("http://blossom.example.com")
      fail("http blossom server must be rejected")
    } catch (_: IllegalArgumentException) {}
    try {
      BlossomBlob.normalizeServerUrl("https://localhost")
      fail("localhost blossom server must be rejected")
    } catch (_: IllegalArgumentException) {}

    val server = okhttp3.mockwebserver.MockWebServer()
    val cacheDir = java.nio.file.Files.createTempDirectory("blossom-cache-test").toFile()
    try {
      server.start()
      server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(200).setBody("{}"))
      val baseUrl = server.url("/").toString().trimEnd('/')
      val client = com.reader.app.nostr.BlossomClient(okhttp3.OkHttpClient(), cacheDir, allowInsecureForTest = true)
      val key = Secp256k1.randomPrivateKey()
      val original = "offline encrypted figure bytes".toByteArray(Charsets.UTF_8)

      val descriptor = client.upload(baseUrl, original, "image/png", key)
      val putReq = server.takeRequest()
      assertEquals("PUT", putReq.method)
      assertEquals("/upload", putReq.path)
      val authHeader = putReq.getHeader("Authorization")
      assertNotNull(authHeader)
      assertTrue(authHeader!!.startsWith("Nostr "))
      val uploadedCiphertext = putReq.body.readByteArray()

      // First fetch hits encrypted disk cache without making a network request.
      assertArrayEquals(original, client.fetchAndDecrypt(descriptor))
      assertEquals(1, server.requestCount)

      // Deleting the local cache forces a network GET and re-populates cache.
      cacheDir.listFiles()?.forEach { it.delete() }
      server.enqueue(
        okhttp3.mockwebserver.MockResponse()
          .setResponseCode(200)
          .setBody(okio.Buffer().write(uploadedCiphertext)),
      )
      assertArrayEquals(original, client.fetchAndDecrypt(descriptor))
      assertEquals(2, server.requestCount)
    } finally {
      server.shutdown()
      cacheDir.deleteRecursively()
    }
  }
}
