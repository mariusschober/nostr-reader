package com.reader.app

import com.reader.app.nostr.*
import com.reader.app.sync.withForegroundQueues
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.serialization.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

class RelayReceiveTest {
  @Test fun foregroundQueuesAcceptLateEventsAndCloseOnCancellation() = runBlocking {
    val ready = CompletableDeferred<Channel<NostrEvent>>()
    val acknowledged = CompletableDeferred<Unit>()
    val session = launch {
      withForegroundQueues { events, signals ->
        launch { for (event in events) signals.send(Unit) }
        launch { for (signal in signals) acknowledged.complete(Unit) }
        ready.complete(events)
      }
    }
    withTimeout(5_000) {
      val events = ready.await()
      val event = NostrEvent("id", "sender", 1, 1059, emptyList(), "fixture", "sig")
      assertTrue(events.trySend(event).isSuccess)
      acknowledged.await()
      session.cancelAndJoin()
      assertTrue(events.trySend(event).isClosed)
    }
  }

  @Test fun rollingWindowRepeatsCappedPrefixWithoutHistoryCoverage() {
    val server = MockWebServer()
    val key = Secp256k1.randomPrivateKey()
    val pubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(key))
    val events = (1L..33L).map { NostrCodec.signEvent(pubkey, it, 1059, emptyList(), "synthetic-$it", key) }
    repeat(2) {
      server.enqueue(MockResponse().withWebSocketUpgrade(object : MockRelaySocket() {
        override fun onMessage(socket: WebSocket, text: String) {
          val frame = StrictJson.parse(text).jsonArray
          if (frame[0].jsonPrimitive.content == "REQ") {
            val id = frame[1].jsonPrimitive.content
            events.take(32).forEach { socket.send("[\"EVENT\",\"$id\",${it.toJson()}]") }
            socket.send("[\"EOSE\",\"$id\"]")
          }
        }
      }))
    }
    server.start()
    try {
      val client = RelayClient(okhttp3.OkHttpClient())
      val url = server.url("/").toString().replaceFirst("http", "ws")
      val first = client.subscribe(url, pubkey, 0, listOf(1059), 1)
      val second = client.subscribe(url, pubkey, 0, listOf(1059), 1)
      assertEquals(32, first.size)
      assertEquals(first.map { it.id }, second.map { it.id })
      assertFalse(second.any { it.id == events.last().id })
    } finally { server.shutdown() }
  }

  @Test fun deliversOnArrivalAndClosesOnInterruption() {
    val received = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val server = MockWebServer()
    val key = Secp256k1.randomPrivateKey()
    val pubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(key))
    val event = NostrCodec.signEvent(pubkey, 1, 1059, emptyList(), "synthetic", key)
    server.enqueue(MockResponse().withWebSocketUpgrade(object : MockRelaySocket() {
      override fun onMessage(socket: WebSocket, text: String) {
        val frame = StrictJson.parse(text).jsonArray
        if (frame[0].jsonPrimitive.content == "REQ") {
          val id = frame[1].jsonPrimitive.content
          socket.send("[\"EVENT\",\"$id\",${event.toJson()}]")
          socket.send("[\"EOSE\",\"$id\"]")
        }
      }
      override fun onClosing(socket: WebSocket, code: Int, reason: String) { closed.countDown(); socket.close(code, reason) }
      override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) { closed.countDown() }
    }))
    server.start()
    val executor = Executors.newSingleThreadExecutor()
    try {
      val future = executor.submit {
        RelayClient(okhttp3.OkHttpClient()).subscribe(server.url("/").toString().replaceFirst("http", "ws"), pubkey, 0, listOf(1059), 60) {
          assertEquals(event.id, it.id)
          received.countDown()
        }
      }
      assertTrue("arrival cannot wait for the 60 second collection window", received.await(2, TimeUnit.SECONDS))
      future.cancel(true)
      assertTrue("interruption must close its socket", closed.await(2, TimeUnit.SECONDS))
    } finally { executor.shutdownNow(); server.shutdown() }
  }

  @Test fun closedSubscriptionIsNotHealthyEmptySuccess() {
    val server = MockWebServer()
    server.enqueue(MockResponse().withWebSocketUpgrade(object : MockRelaySocket() {
      override fun onMessage(socket: WebSocket, text: String) {
        val frame = StrictJson.parse(text).jsonArray
        if (frame[0].jsonPrimitive.content == "REQ") {
          socket.send("[\"CLOSED\",${frame[1]},\"restricted\"]")
          socket.close(1000, "closed")
        }
      }
    }))
    server.start()
    try {
      try {
        RelayClient(okhttp3.OkHttpClient()).subscribe(server.url("/").toString().replaceFirst("http", "ws"), "00".repeat(32), 0, listOf(1059), 1)
        fail("closed subscription must fail")
      } catch (_: java.io.IOException) {}
    } finally { server.shutdown() }
  }

  @Test fun deeplyNestedJsonIsRejectedBeforeRecursiveParserExhaustion() {
    try { StrictJson.parse("[".repeat(1000) + "0" + "]".repeat(1000)); fail("nesting limit") }
    catch (_: IllegalArgumentException) {}
  }

  @Test fun cancelledPublicationClosesSocketBeforeReturning() {
    val opened = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val server = MockWebServer()
    server.enqueue(MockResponse().withWebSocketUpgrade(object : MockRelaySocket() {
      override fun onMessage(socket: WebSocket, text: String) { opened.countDown() }
      override fun onClosing(socket: WebSocket, code: Int, reason: String) { closed.countDown(); socket.close(code, reason) }
      override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) { closed.countDown() }
    }))
    server.start()
    val executor = Executors.newSingleThreadExecutor()
    try {
      val key = Secp256k1.randomPrivateKey()
      val event = NostrCodec.signEvent(Secp256k1.bytesToHex(Secp256k1.getPublicKey(key)), 1, 1059, emptyList(), "synthetic", key)
      val future = executor.submit { RelayClient(okhttp3.OkHttpClient()).publishDetailed(server.url("/").toString().replaceFirst("http", "ws"), event, 60) }
      assertTrue(opened.await(2, TimeUnit.SECONDS))
      future.cancel(true)
      assertTrue("cancelled publication leaked its socket", closed.await(2, TimeUnit.SECONDS))
    } finally { executor.shutdownNow(); server.shutdown() }
  }

  @Test fun earlySocketCloseAfterEoseIsDegradedNotHealthy() {
    val server = MockWebServer()
    server.enqueue(MockResponse().withWebSocketUpgrade(object : MockRelaySocket() {
      override fun onMessage(socket: WebSocket, text: String) {
        val frame = StrictJson.parse(text).jsonArray
        if (frame[0].jsonPrimitive.content == "REQ") {
          socket.send("[\"EOSE\",${frame[1]}]")
          socket.close(1000, "synthetic disconnection")
        }
      }
    }))
    server.start()
    try {
      try {
        RelayClient(okhttp3.OkHttpClient()).subscribe(server.url("/").toString().replaceFirst("http", "ws"), "00".repeat(32), 0, listOf(1059), 1)
        fail("early close must report degraded visible receive coverage")
      } catch (_: java.io.IOException) {}
    } finally { server.shutdown() }
  }

  @Test fun closeOnEoseReturnsImmediatelyWithoutWaitingForWindow() {
    val server = MockWebServer()
    val key = Secp256k1.randomPrivateKey()
    val pubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(key))
    val event = NostrCodec.signEvent(pubkey, 1, 1059, emptyList(), "synthetic", key)
    server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
      override fun onMessage(socket: WebSocket, text: String) {
        val frame = StrictJson.parse(text).jsonArray
        if (frame[0].jsonPrimitive.content == "REQ") {
          val id = frame[1].jsonPrimitive.content
          socket.send("[\"EVENT\",\"$id\",${event.toJson()}]")
          socket.send("[\"EOSE\",\"$id\"]")
        }
      }
    }))
    server.start()
    try {
      val started = System.nanoTime()
      val events = RelayClient(okhttp3.OkHttpClient()).subscribe(
        server.url("/").toString().replaceFirst("http", "ws"),
        pubkey,
        0,
        listOf(1059),
        collectSecs = 20,
        closeOnEose = true,
      )
      val elapsedMs = (System.nanoTime() - started) / 1_000_000
      assertEquals(1, events.size)
      assertEquals(event.id, events.single().id)
      assertTrue("closeOnEose should not block for full 20s collect window (took ${elapsedMs}ms)", elapsedMs < 5000)
    } finally { server.shutdown() }
  }

  @Test fun closeOnEoseToleratesImmediateServerCloseAfterEose() {
    val server = MockWebServer()
    server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
      override fun onMessage(socket: WebSocket, text: String) {
        val frame = StrictJson.parse(text).jsonArray
        if (frame[0].jsonPrimitive.content == "REQ") {
          socket.send("[\"EOSE\",${frame[1]}]")
          socket.close(1000, "done")
        }
      }
    }))
    server.start()
    try {
      val events = RelayClient(okhttp3.OkHttpClient()).subscribe(
        server.url("/").toString().replaceFirst("http", "ws"),
        "00".repeat(32),
        0,
        listOf(1059),
        collectSecs = 5,
        closeOnEose = true,
      )
      assertTrue(events.isEmpty())
    } finally { server.shutdown() }
  }

  @Test fun sealAndWrapJittersExpirationTagWhileRemainingValid() {
    val sender = Secp256k1.randomPrivateKey()
    val recipient = Secp256k1.randomPrivateKey()
    val recipientPub = Secp256k1.bytesToHex(Secp256k1.getPublicKey(recipient))
    val senderPub = Secp256k1.bytesToHex(Secp256k1.getPublicKey(sender))
    val expirations = mutableSetOf<Long>()
    repeat(6) {
      val wrap = NostrCodec.sealAndWrap(sender, recipientPub, "{\"protocol\":\"reader/2\",\"type\":\"ping\"}").second
      val exp = wrap.tags.single { it.firstOrNull() == "expiration" }[1].toLong()
      expirations += exp
      val unwrapped = NostrCodec.unwrapAndVerify(wrap, recipient, senderPub)
      assertTrue(unwrapped.contains("\"ping\""))
    }
    assertTrue("expiration tags should be jittered across wrappers", expirations.size > 1)
  }

  @Test fun streamDeliversLiveEventsAndClosesOnCancellation() {
    val received = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val server = MockWebServer()
    val key = Secp256k1.randomPrivateKey()
    val pubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(key))
    val event = NostrCodec.signEvent(pubkey, 1, 1059, emptyList(), "live", key)
    server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
      override fun onMessage(socket: WebSocket, text: String) {
        val frame = StrictJson.parse(text).jsonArray
        if (frame[0].jsonPrimitive.content == "REQ") {
          val id = frame[1].jsonPrimitive.content
          socket.send("[\"EOSE\",\"$id\"]")
          socket.send("[\"EVENT\",\"$id\",${event.toJson()}]")
        }
      }
      override fun onClosing(socket: WebSocket, code: Int, reason: String) { closed.countDown(); socket.close(code, reason) }
      override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) { closed.countDown() }
    }))
    server.start()
    try {
      runBlocking {
        val job = launch(Dispatchers.IO) {
          RelayClient(okhttp3.OkHttpClient()).stream(
            server.url("/").toString().replaceFirst("http", "ws"),
            pubkey,
            0,
            listOf(1059),
          ) { ev ->
            if (ev.id == event.id) received.countDown()
          }
        }
        assertTrue("live event must arrive immediately after EOSE", received.await(3, TimeUnit.SECONDS))
        job.cancel()
        assertTrue("cancelling stream must close socket", closed.await(3, TimeUnit.SECONDS))
      }
    } finally { server.shutdown() }
  }
}
