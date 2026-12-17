package com.reader.app

import com.reader.app.nostr.NostrEvent
import com.reader.app.sync.HistoryScanner
import org.junit.Assert.*
import org.junit.Test

class HistoryScannerTest {
  private fun fakeEvent(id: String, createdAt: Long) = NostrEvent(
    id = id.padStart(64, '0'),
    pubkey = "a".repeat(64),
    createdAt = createdAt,
    kind = 1059,
    tags = emptyList(),
    content = "",
    sig = "b".repeat(128),
  )

  @Test fun subdividesWindowWhenRelayHitsThresholdAndDeduplicatesEvents() {
    val queried = mutableListOf<HistoryScanner.Window>()
    val delivered = mutableListOf<String>()
    val allEvents = (1..100).map { i -> fakeEvent(i.toString(16), 1000L + i) }

    val complete = HistoryScanner.scan(
      since = 1000L,
      until = 1100L,
      maxSteps = 8,
      subdivisionThreshold = 64,
      query = { w ->
        queried += w
        // Simulate a relay capping responses at 64 events per REQ.
        allEvents.filter { it.createdAt in w.since..w.until }.take(64)
      },
      onEvent = { delivered += it.id },
    )

    assertTrue("scan should complete after subdividing saturated window", complete)
    assertEquals(3, queried.size)
    assertEquals(100, delivered.size)
    assertEquals(100, delivered.toSet().size)
  }

  @Test fun completesInSingleStepBelowThreshold() {
    var calls = 0
    val delivered = mutableListOf<String>()
    val complete = HistoryScanner.scan(
      since = 1000L,
      until = 2000L,
      query = { calls++; listOf(fakeEvent("1", 1500L), fakeEvent("2", 1600L)) },
      onEvent = { delivered += it.id },
    )
    assertTrue(complete)
    assertEquals(1, calls)
    assertEquals(2, delivered.size)
  }
}
