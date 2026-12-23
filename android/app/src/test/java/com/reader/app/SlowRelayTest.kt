package com.reader.app

import com.reader.app.nostr.*
import com.reader.app.sync.Handover
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class SlowRelayTest {
  private fun relay(answer: (WebSocket, JsonArray) -> Unit) = MockWebServer().apply {
    dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
      override fun dispatch(request: RecordedRequest) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) = answer(webSocket, StrictJson.parse(text).jsonArray)
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
      })
    }
    start()
  }
  private val MockWebServer.address get() = url("/").toString().replace("http://", "ws://")
  private val key = Secp256k1.randomPrivateKey()
  private val pubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(key))
  private val now = System.currentTimeMillis() / 1000
  private val events = (1L..3L).map { NostrCodec.signEvent(pubkey, now - it, WRAP_KIND, listOf(listOf("p", pubkey)), "text", key) }

  @Test fun whatArrivedBeforeTheTimeWasUpIsHandedOver() {
    for (breaks in listOf(false, true)) {
      val relay = relay { socket, frame ->
        if (frame[0].jsonPrimitive.content == "REQ") {
          events.forEach { socket.send("[\"EVENT\",${frame[1]},${it.toJson()}]") }
          if (breaks) socket.close(1001, "going away")
        }
      }
      val error = assertThrows(PartialAnswerException::class.java) {
        RelayClient(OkHttpClient()).subscribe(relay.address, pubkey, now - 100, listOf(WRAP_KIND), 1, key, now, 256)
      }
      assertEquals(events.map { it.id }, error.events.map { it.id })
      relay.shutdown()
    }
  }

  @Test fun aRefusalIsNotAFailure() {
    val answers = mapOf("invalid: event too large" to Handover.REFUSED, "blocked: this kind is not welcome" to Handover.REFUSED,
      "rate-limited: slow down" to Handover.FAILED, "error: could not connect to the database" to Handover.FAILED, "" to Handover.FAILED)
    for ((reason, expected) in answers) {
      val relay = relay { socket, frame -> if (frame[0].jsonPrimitive.content == "EVENT") socket.send("[\"OK\",\"${events[0].id}\",false,\"$reason\"]") }
      assertEquals(reason, expected, Handover.of(RelayClient(OkHttpClient()).publishDetailed(relay.address, events[0], 5, key)))
      relay.shutdown()
    }
  }
}
