package com.reader.app.nostr

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.math.ec.ECAlgorithms
import org.bouncycastle.math.ec.ECPoint
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/** secp256k1 via BouncyCastle EC math. No NDK. BIP-340 Schnorr + ECDH. */
object Secp256k1 {
  private val params = SECNamedCurves.getByName("secp256k1")
  private val curve = params.curve
  private val G: ECPoint = params.g
  private val N: BigInteger = params.n
  private val P: BigInteger = curve.field.characteristic
  private val random = SecureRandom()
  private const val HEX = "0123456789abcdef"

  fun taggedHash(tag: String, vararg parts: ByteArray): ByteArray {
    val tagHash = MessageDigest.getInstance("SHA-256").digest(tag.toByteArray(Charsets.UTF_8))
    val md = MessageDigest.getInstance("SHA-256")
    md.update(tagHash)
    md.update(tagHash)
    for (p in parts) md.update(p)
    return md.digest()
  }

  fun sha256(vararg parts: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    for (p in parts) md.update(p)
    return md.digest()
  }

  fun bytesToHex(b: ByteArray): String {
    val out = CharArray(b.size * 2)
    for (i in b.indices) {
      val value = b[i].toInt() and 0xff
      out[i * 2] = HEX[value ushr 4]
      out[i * 2 + 1] = HEX[value and 15]
    }
    return String(out)
  }

  fun hexToBytes(hex: String): ByteArray {
    require(hex.length % 2 == 0) { "odd hex" }
    return ByteArray(hex.length / 2) { i ->
      hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
  }

  fun randomPrivateKey(): ByteArray {
    while (true) {
      val b = ByteArray(32)
      random.nextBytes(b)
      val d = BigInteger(1, b)
      if (d > BigInteger.ZERO && d < N) return to32(d)
    }
  }

  private fun to32(d: BigInteger): ByteArray {
    val b = d.toByteArray()
    return when {
      b.size == 32 -> b
      b.size == 33 && b[0] == 0.toByte() -> b.copyOfRange(1, 33)
      b.size < 32 -> ByteArray(32 - b.size) + b
      else -> throw IllegalArgumentException("bad scalar")
    }
  }

  private fun hasEvenY(p: ECPoint): Boolean {
    val n = p.normalize()
    return !n.yCoord.toBigInteger().testBit(0)
  }

  private fun xBytes(p: ECPoint): ByteArray {
    val x = p.normalize().xCoord.toBigInteger()
    return to32(x)
  }

  /** BIP-340 lift_x: the unique even-Y curve point for an x coordinate. */
  private fun liftX(pubkeyX: ByteArray): ECPoint {
    require(pubkeyX.size == 32) { "pubkey must be 32 bytes" }
    val x = BigInteger(1, pubkeyX)
    require(x < P) { "pubkey out of range" }
    val c = x.modPow(BigInteger.valueOf(3), P).add(BigInteger.valueOf(7)).mod(P)
    val y = c.modPow(P.add(BigInteger.ONE).divide(BigInteger.valueOf(4)), P)
    require(y.modPow(BigInteger.valueOf(2L), P) == c) { "pubkey is not on curve" }
    val evenY = if (y.testBit(0)) P.subtract(y) else y
    val point = curve.createPoint(x, evenY).normalize()
    require(!point.isInfinity && point.isValid) { "pubkey is not on curve" }
    return point
  }

  fun isValidXOnlyPublicKey(pubkeyX: ByteArray): Boolean = try {
    liftX(pubkeyX)
    true
  } catch (_: Exception) {
    false
  }

  /** BIP-340 x-only pubkey for a private key. */
  fun getPublicKey(seckey: ByteArray): ByteArray {
    val d = BigInteger(1, seckey)
    require(d > BigInteger.ZERO && d < N) { "bad seckey" }
    // Negating a point flips only y; the BIP-340 x-only coordinate is identical.
    val p = G.multiply(d).normalize()
    return xBytes(p)
  }

  /** ECDH shared x-coordinate (NIP-44 input). */
  fun ecdh(seckey: ByteArray, pubkeyX: ByteArray): ByteArray {
    val d = BigInteger(1, seckey)
    require(seckey.size == 32 && d > BigInteger.ZERO && d < N) { "bad seckey" }
    val shared = liftX(pubkeyX).multiply(d).normalize()
    require(!shared.isInfinity) { "ecdh infinity" }
    return xBytes(shared)
  }

  /** BIP-340 sign. Returns 64-byte sig. */
  fun schnorrSign(msg32: ByteArray, seckey: ByteArray, auxRand: ByteArray = ByteArray(32).also { random.nextBytes(it) }): ByteArray {
    require(msg32.size == 32)
    require(seckey.size == 32)
    require(auxRand.size == 32)
    val d0 = BigInteger(1, seckey)
    require(d0 > BigInteger.ZERO && d0 < N)
    val p = G.multiply(d0).normalize()
    val d = if (hasEvenY(p)) d0 else N.subtract(d0)
    val dBytes = to32(d)
    val aux = taggedHash("BIP0340/aux", auxRand)
    val tBytes = ByteArray(32) { i -> (dBytes[i].toInt() xor aux[i].toInt()).toByte() }
    val pub = xBytes(p)
    val k0 = BigInteger(1, taggedHash("BIP0340/nonce", tBytes, pub, msg32)).mod(N)
    require(k0 != BigInteger.ZERO) { "derived nonce is zero" }
    val rPoint = G.multiply(k0).normalize()
    val k = if (hasEvenY(rPoint)) k0 else N.subtract(k0)
    val r = xBytes(rPoint)
    val e = BigInteger(1, taggedHash("BIP0340/challenge", r, pub, msg32)).mod(N)
    val s = k.add(e.multiply(d)).mod(N)
    val signature = r + to32(s)
    require(schnorrVerify(msg32, pub, signature)) { "self-verification failed" }
    return signature
  }

  /** BIP-340 verify. */
  fun schnorrVerify(msg32: ByteArray, pubkeyX: ByteArray, sig: ByteArray): Boolean {
    try {
      require(msg32.size == 32 && pubkeyX.size == 32 && sig.size == 64)
      val r = sig.copyOfRange(0, 32)
      val rInt = BigInteger(1, r)
      val s = BigInteger(1, sig.copyOfRange(32, 64))
      if (rInt >= P || s >= N) return false
      val point = liftX(pubkeyX)
      val e = BigInteger(1, taggedHash("BIP0340/challenge", r, pubkeyX, msg32)).mod(N)
      // Both products in one pass; everything here is public, so timing tells nothing.
      val rPoint = ECAlgorithms.sumOfTwoMultiplies(G, s, point, N.subtract(e)).normalize()
      if (rPoint.isInfinity || !hasEvenY(rPoint)) return false
      return xBytes(rPoint).contentEquals(r)
    } catch (e: Exception) {
      return false
    }
  }
}
