package com.reader.app

import com.reader.app.nostr.NameLookup
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class NameLookupTest {
  private val address = arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 1, 1)))

  @Test fun twoPassesOverSixRelaysShareSlowLookups() {
    val asked = AtomicInteger()
    val names = NameLookup { asked.incrementAndGet(); Thread.sleep(300); address }
    val good = AtomicInteger()
    val started = System.nanoTime()
    (0 until 12).map { n -> thread { names.lookup("relay${n % 6}.example"); good.incrementAndGet() } }.forEach { it.join() }
    assertEquals(12, good.get())
    assertEquals(6, asked.get())
    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_500)
  }

  @Test fun aHangingHostBlocksOnlyThoseWhoAskForIt() {
    val release = CountDownLatch(1)
    val names = NameLookup(waitMillis = 300) { if (it == "dead.example") release.await(); address }
    try {
      val waiting = (0 until 20).map { thread { try { names.lookup("dead.example"); fail() } catch (_: UnknownHostException) { } } }
      assertEquals(1, names.lookup("article.example").size)
      waiting.forEach { it.join(2_000); assertFalse(it.isAlive) }
    } finally { release.countDown() }
  }

  @Test fun goodAnswersAreKeptForAMinuteAndFailuresAreNot() {
    var clock = 0L
    val asked = AtomicInteger()
    val names = NameLookup(now = { clock }) { if (asked.incrementAndGet() == 1) throw UnknownHostException() else address }
    try { names.lookup("a.example"); fail() } catch (_: UnknownHostException) { }
    names.lookup("a.example"); names.lookup("a.example")
    assertEquals(2, asked.get())
    clock = 61_000
    names.lookup("a.example")
    assertEquals(3, asked.get())
  }
}
