package com.reader.app.sync

import android.content.Context
import com.reader.app.data.ChannelEntity
import com.reader.app.data.PeerEntity
import com.reader.app.data.ReaderDb
import com.reader.app.nostr.*
import com.reader.app.readerRelayClient
import com.reader.app.security.KeystoreWrap
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.security.SecureRandom
import java.util.UUID

/**
 * The side of reader-pair/2 that shows the code, which used to be Chrome's alone. The other phone
 * scans it and does what it does for Chrome. The connection that results is an ordinary channel, with
 * a key of its own at either end, so receiving, receipts and disconnecting work as they are.
 */
class PhoneInvite(
  context: Context,
  private val db: ReaderDb = ReaderDb.get(context),
  private val keys: KeystoreWrap = KeystoreWrap(context),
  private val read: suspend (relay: String, recipient: String, since: Long, key: ByteArray) -> List<NostrEvent> =
    context.readerRelayClient().let { relays -> { url, recipient, since, key ->
      runInterruptible(Dispatchers.IO) { relays.subscribe(url, recipient, since, listOf(WRAP_KIND), 5, key, closeOnEose = true) }
    } },
  private val publish: suspend (relay: String, event: NostrEvent, key: ByteArray) -> Boolean =
    context.readerRelayClient().let { relays -> { url, event, key -> runInterruptible(Dispatchers.IO) { relays.publishDetailed(url, event, 10, key) }.accepted } },
  private val clock: () -> Long = System::currentTimeMillis,
) {
  /** A code on the screen. Its keys are nowhere but in memory: closing the screen makes it worthless. */
  class Code internal constructor(val request: ValidatedPairingRequest, internal val pairingKey: ByteArray, internal val deviceKey: ByteArray) {
    val text: String get() = request.json.toString()
  }

  suspend fun create(): Code {
    val pairingKey = Secp256k1.randomPrivateKey()
    val deviceKey = Secp256k1.randomPrivateKey()
    // The relays this phone uses already, among them those the reader chose in Chrome.
    val relays = withContext(Dispatchers.IO) { db.channels().active() }.firstOrNull()?.relays() ?: READER_DEFAULT_RELAYS
    return Code(PairingProtocol.createRequest(random(16), pubkey(pairingKey), pubkey(deviceKey), random(32), relays, clock() / 1000), pairingKey, deviceKey)
  }

  /** Look once for an answer to [code]. Returns the connection that has to be confirmed. */
  suspend fun answer(code: Code): String? {
    val now = clock() / 1000
    val request = code.request
    val found = collect(request.relays, request.pairingPubkey, request.createdAt, code.pairingKey)
    for ((event, _) in found) {
      val response = runCatching {
        val envelope = NostrCodec.unwrapAndVerifyEnvelope(event, code.pairingKey, expectedProtocols = setOf(PAIRING_PROTOCOL), nowSecs = now)
        PairingProtocol.validatePairResponse(StrictJson.parseObject(envelope.payloadJson), request, envelope.senderPubkey, now)
      }.getOrNull() ?: continue
      val answered = found.filter { it.first.id == event.id }.map { it.second }.distinct()
      val channelId = UUID.randomUUID().toString()
      val channel = ChannelEntity(channelId, request.chromeDevicePubkey, response, clock(), null, JsonArray(request.relays.map(::JsonPrimitive)).toString(),
        2, "provisioning", sessionId = request.sessionId, pairingPubkey = request.pairingPubkey, pairingNonce = request.nonce,
        pairingRequestJson = code.text, relaySetDigest = request.relaySetDigest, pendingExpiresAt = request.expiresAt + PAIRING_MESSAGE_TTL_SECS,
        acceptedRelaysJson = JsonArray(answered.map(::JsonPrimitive)).toString(), updatedAt = clock())
      withContext(Dispatchers.IO) {
        // The key is stored before anything counts on it, as on the other side.
        db.channels().upsert(channel)
        try { keys.sealChannelKey(channelId, code.deviceKey) }
        catch (error: Exception) { db.channels().revoke(channelId, clock()); throw error }
        db.channels().upsert(channel.copy(state = "confirming"))
        // Known before its first word: what a phone passes on is treated differently from what Chrome sends.
        db.links().putPeer(PeerEntity(channelId, kind = "android"))
      }
      return channelId
    }
    return null
  }

  /** Confirm the answer and look for the other phone's last word. Returns whether both are connected. */
  suspend fun confirm(channelId: String): Boolean {
    val channel = withContext(Dispatchers.IO) { db.channels().byId(channelId) } ?: return false
    if (channel.state == "active") return true
    if (channel.state != "confirming") return false
    val now = clock() / 1000
    val key = withContext(Dispatchers.IO) { keys.openChannelKey(channelId) } ?: return false
    val stored = channel.pairingRequestJson!!
    val request = PairingProtocol.validateRequest(stored, StrictJson.parseObject(stored)["createdAt"]!!.jsonPrimitive.long)
    if (channel.nextAttemptAt == null || channel.nextAttemptAt <= now) {
      val answered = acceptedAckRelays(channel.acceptedRelaysJson.orEmpty(), request.relays).toList()
      val ack = PairingProtocol.createPairAck(request, channel.trustedSenderPubkey, answered, now).toString()
      coroutineScope {
        request.relays.map { url -> async {
          val wrap = withContext(Dispatchers.Default) { NostrCodec.sealAndWrap(key, channel.trustedSenderPubkey, ack, expireSecs = PAIRING_MESSAGE_TTL_SECS).second }
          try { publish(url, wrap, key) } catch (error: CancellationException) { throw error } catch (_: Exception) { false }
        } }.awaitAll()
      }
      withContext(Dispatchers.IO) {
        db.channels().updatePairingState(channelId, "confirming", channel.acceptedRelaysJson, channel.attemptCount + 1, now + 15, null, clock())
      }
    }
    for ((event, _) in collect(request.relays, request.chromeDevicePubkey, request.createdAt, key)) {
      val valid = runCatching {
        val envelope = NostrCodec.unwrapAndVerifyEnvelope(event, key, channel.trustedSenderPubkey, setOf(PAIRING_PROTOCOL), now)
        PairingProtocol.validatePairComplete(StrictJson.parseObject(envelope.payloadJson), request, channel.trustedSenderPubkey, envelope.senderPubkey, now)
      }.isSuccess
      if (valid) return withContext(Dispatchers.IO) { db.channels().promoteConfirmed(channelId, clock()) } == 1
    }
    return false
  }

  /** Finish what an interrupted screen left behind. Returns whether something is still open. */
  suspend fun processDue(): Boolean {
    var open = false
    for (channel in withContext(Dispatchers.IO) { db.channels().confirming() }) {
      if (try { !confirm(channel.channelId) } catch (error: CancellationException) { throw error } catch (_: Exception) { true }) open = true
    }
    return open
  }

  private suspend fun collect(relays: List<String>, recipient: String, createdAt: Long, key: ByteArray): List<Pair<NostrEvent, String>> = coroutineScope {
    relays.map { url -> async {
      // Outer times lie up to two days in the past.
      try { read(url, recipient, createdAt - 172_800 - 600, key).map { it to url } }
      catch (error: CancellationException) { throw error } catch (_: Exception) { emptyList() }
    } }.awaitAll().flatten()
  }

  private fun pubkey(key: ByteArray) = Secp256k1.bytesToHex(Secp256k1.getPublicKey(key))
  private fun random(bytes: Int) = Secp256k1.bytesToHex(ByteArray(bytes).also(SecureRandom()::nextBytes))
}
