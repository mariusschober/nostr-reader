package com.reader.app

import com.reader.app.sync.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class HistoryCoverageTest {
  @Test fun cappedHistoriesResumeUntilAllTimestampBucketsAreCovered() = runTest {
    for (cap in listOf(32, 64, 256)) {
      val events = (1L..1200L).toList()
      val stored = mutableSetOf<Long>()
      var asked = 0
      var read = 0
      var checkpoint = HistoryCoverage.start(0, 1300)
      repeat(150) {
        if (checkpoint.pending.isNotEmpty()) scanHistory(checkpoint, createdAt = { it },
          query = { w -> asked++; events.filter { it in w.since..w.until }.sortedDescending().take(minOf(cap, w.limit)).also { read += it.size } },
          consume = { stored += it }, checkpoint = { checkpoint = it })
      }
      assertTrue("read $read events in $asked questions", read < events.size + asked + 1)
      assertTrue(checkpoint.pending.isEmpty())
      assertTrue(checkpoint.incomplete.isEmpty())
      assertEquals(events.toSet(), stored)
    }
  }
  @Test fun saturatedTiesStayExplicitAndStorageFailureCannotAdvanceCoverage() = runTest {
    val start = HistoryCoverage.start(1, 1)
    var saved = start
    val result = scanHistory(start, createdAt = { 1L }, query = { List(32) { it } }, consume = {}, checkpoint = { saved = it })
    assertEquals(listOf(HistoryWindow(1, 1)), result.incomplete)
    saved = start
    try {
      scanHistory(start, createdAt = { 1L }, query = { listOf(1) }, consume = { throw java.io.IOException("full") }, checkpoint = { saved = it })
      fail("storage failure must escape")
    } catch (_: java.io.IOException) { }
    assertEquals(start, saved)
  }

  private fun event(at: Long) = com.reader.app.nostr.NostrEvent("", "", at, 1059, emptyList(), "", "")

  @Test fun aSlowConnectionUsesWhatArrived() = runTest {
    val stored = (1L..200L).map { event(it) }.sortedByDescending { it.createdAt }
    val got = mutableListOf<Long>()
    val limits = mutableListOf<Int>()
    val end = scanHistory(HistoryCoverage.start(0, 300), createdAt = com.reader.app.nostr.NostrEvent::createdAt, query = { w ->
      limits += w.limit
      val page = stored.filter { it.createdAt in w.since..w.until }.take(w.limit)
      if (page.size > 45) throw com.reader.app.nostr.PartialAnswerException(page.take(45))
      page
    }, consume = { got += it.createdAt }, checkpoint = {})
    assertTrue(end.pending.isEmpty() && end.incomplete.isEmpty())
    assertEquals((1L..200L).toSet(), got.toSet())
    assertEquals(listOf(256, 45), limits.distinct())
    // Nothing at all is a failure; the wrong order proves nothing about what is missing, but is kept.
    try {
      scanHistory<com.reader.app.nostr.NostrEvent>(HistoryCoverage.start(0, 300), createdAt = { it.createdAt }, query = { throw com.reader.app.nostr.PartialAnswerException(emptyList()) }, consume = {}, checkpoint = {})
      fail("a silent relay must count as failed")
    } catch (_: java.io.IOException) { }
    got.clear()
    val part = scanHistory(HistoryCoverage.start(0, 300), budget = 1, createdAt = com.reader.app.nostr.NostrEvent::createdAt,
      query = { throw com.reader.app.nostr.PartialAnswerException(listOf(event(5), event(9))) }, consume = { got += it.createdAt }, checkpoint = {})
    assertEquals(listOf(5L, 9L), got)
    assertEquals(listOf(HistoryWindow(0, 300, 64)), part.pending)
  }

  @Test fun aMessageWithoutRoomIsReadAgainNextTime() = runTest {
    val sent = (0L until 30L).map { now - it * 6 * 3_600 }
    var room = 10
    val got = mutableSetOf<Long>()
    suspend fun read(state: HistoryCoverage) = scanHistory(state, createdAt = { it }, query = { w -> sent.filter { it in w.since..w.until }.take(w.limit) },
      consume = { if (it !in got) { if (got.size == room) throw StagingCapacityException(); got += it } }, checkpoint = {})
    val first = read(HistoryCoverage.plan(null, now))
    assertEquals(sent.last(), first.skippedSince)
    assertTrue(first.pending.isEmpty())
    room = 100
    val second = read(HistoryCoverage.plan(first, now + 60))
    assertEquals(sent.toSet(), got)
    assertNull(second.skippedSince)
  }

  private val day = 86_400L
  private val now = 100 * day

  @Test fun nextScanBeginsWhereTheLastCompleteOneBegan() = runTest {
    val first = HistoryCoverage.plan(null, now)
    assertEquals(now - 10 * day, first.pending.single().since)
    val done = scanHistory(first, createdAt = { it }, query = { emptyList<Long>() }, consume = {}, checkpoint = {})
    assertEquals(now, done.completedAt)
    val next = HistoryCoverage.plan(done, now + 3_600)
    assertEquals(now - HistoryCoverage.BACKDATED_SECS, next.pending.single().since)
    // Away for two weeks: never further back than relays keep messages.
    assertEquals(now + 4 * day, HistoryCoverage.plan(done, now + 14 * day).pending.single().since)
  }
  @Test fun interruptedScanGoesOnAndDoesNotCountAsComplete() = runTest {
    val first = HistoryCoverage.plan(null, now)
    val part = scanHistory(first, budget = 1, createdAt = { it }, query = { w -> (0L until 40L).map { w.until - it * 10 } }, consume = {}, checkpoint = {})
    assertEquals(0L, part.completedAt)
    val resumed = HistoryCoverage.plan(part, now + 600)
    assertEquals(part.pending.map { it.until }, resumed.pending.map { it.until })
    assertEquals(first.completedAt, resumed.completedAt)
    assertEquals(now, scanHistory(resumed, createdAt = { it }, query = { emptyList<Long>() }, consume = {}, checkpoint = {}).completedAt)
  }
  @Test fun aSyncAfterACompleteScanReadsOnlyTheLastDays() = runTest {
    // Three articles a day for ten days, two pieces each, sent with a time up to two days back.
    val sent = (0L until 30L).flatMap { listOf(now - it * 8 * 3_600, now - it * 8 * 3_600 - day) }
    suspend fun read(state: HistoryCoverage): Pair<HistoryCoverage, Int> {
      var count = 0
      val end = scanHistory(state, createdAt = { it }, query = { w -> sent.filter { it in w.since..w.until }.sortedDescending().take(w.limit) },
        consume = { count++ }, checkpoint = {})
      return end to count
    }
    val (complete, all) = read(HistoryCoverage.plan(null, now))
    val (_, again) = read(HistoryCoverage.plan(complete, now + 1_800))
    assertTrue("$all then $again", all >= 55 && again in 1..14)
  }

  private val relays = (1..6).map { "wss://relay$it.example" }
  private fun covered(at: Long) = HistoryCoverage(emptyList(), attemptedAt = at, completedAt = at)

  @Test fun backgroundCheckAsksTwoRelaysInTurnAndReplacesABrokenOne() = runTest {
    val state = relays.mapIndexed { index, url -> url to covered(now - 1_000 + index) }.toMap().toMutableMap()
    val asked = mutableListOf<String>()
    suspend fun check(staged: Long? = null, broken: Set<String> = emptySet()): ScanResult {
      asked.clear()
      return scanRelays(relays, SyncReach.ROTATING, { state[it] }, { staged }, now) { url ->
        asked += url
        if (url in broken) { state[url] = state[url]!!.copy(attemptedAt = now); throw java.io.IOException("down") }
        covered(now).also { state[url] = it }
      }
    }
    assertTrue(check().enough)
    assertEquals(relays.take(2), asked)
    val second = check(broken = setOf(relays[2]))
    assertEquals(listOf(relays[2], relays[3], relays[4]), asked)
    assertTrue(second.enough)
    assertEquals(1, second.failed)
    // An incomplete article makes the others worth asking, but only those not read since its last piece.
    check(staged = now * 1000 - 500)
    assertTrue(relays[5] in asked && asked.size <= 4)
    val offline = scanRelays(relays, SyncReach.ROTATING, { state[it] }, { null }, now) { throw java.io.IOException("offline") }
    assertFalse(offline.enough)
    assertEquals(6, offline.failed)
  }
  @Test fun everyRelayIsReadOnceADay() = runTest {
    val asked = mutableListOf<String>()
    scanRelays(relays, SyncReach.ROTATING, { covered(now - day) }, { null }, now) { asked += it; covered(now) }
    assertEquals(relays.toSet(), asked.toSet())
  }
}
