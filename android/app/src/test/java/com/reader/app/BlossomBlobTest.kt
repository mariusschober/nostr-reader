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
}
