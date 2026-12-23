package com.reader.app.sync

import com.reader.app.core.ReaderCore
import kotlinx.serialization.Serializable

@Serializable data class HistoryWindow(val since: Long, val until: Long, val limit: Int = PAGE) {
  companion object { const val PAGE = 256 }
}

/** What one relay has been asked for. All times are seconds. */
@Serializable data class HistoryCoverage(
  val pending: List<HistoryWindow>, val incomplete: List<HistoryWindow> = emptyList(),
  /** When the scan that is running, or was interrupted, began. */
  val startedAt: Long = 0,
  /** When the last scan that reached its end began. Everything published before that has been read. */
  val completedAt: Long = 0,
  val attemptedAt: Long = 0,
) {
  companion object {
    fun start(since: Long, until: Long) = HistoryCoverage(listOf(HistoryWindow(since, until)))

    /**
     * Messages carry a time up to two days in the past (NIP-59), so "newer than the last scan" has
     * to reach that far back. The rest allows for clocks that disagree.
     */
    const val BACKDATED_SECS = 2 * 86_400L + 2 * 3_600L

    /** Continue an interrupted scan, or ask only for what can have appeared since the last one. */
    fun plan(old: HistoryCoverage?, nowSecs: Long): HistoryCoverage {
      val floor = ReaderCore.syncSince(nowSecs)
      val incomplete = old?.incomplete.orEmpty().filter { it.until >= floor }
      val pending = old?.pending.orEmpty().filter { it.until >= floor }.map { it.copy(since = maxOf(it.since, floor)) }
      if (old != null && pending.isNotEmpty() && old.startedAt > 0) return old.copy(pending = pending, incomplete = incomplete, attemptedAt = nowSecs)
      // A clock that was once ahead must not hide what comes in now.
      val completed = old?.completedAt?.takeIf { it <= nowSecs } ?: 0
      val since = if (completed > 0) maxOf(floor, completed - BACKDATED_SECS) else floor
      return HistoryCoverage(listOf(HistoryWindow(since, nowSecs + 60)), incomplete, nowSecs, completed, nowSecs)
    }
  }
}

/** Relays that answer with fewer events than this have nothing more; no relay caps lower. */
private const val FULL_ANSWER = 32

/**
 * Read a time span from the newest event to the oldest, one page after the other, and nothing twice.
 * A checkpoint follows durable consumption, never receipt into a memory queue.
 */
internal suspend fun <T> scanHistory(
  initial: HistoryCoverage,
  budget: Int = 8,
  createdAt: (T) -> Long,
  query: suspend (HistoryWindow) -> List<T>,
  consume: suspend (T) -> Unit,
  checkpoint: suspend (HistoryCoverage) -> Unit,
): HistoryCoverage {
  var state = initial
  repeat(budget) {
    val window = state.pending.firstOrNull() ?: return state
    val events = try { query(window) } catch (_: com.reader.app.nostr.ReceiveBudgetException) { null }
    events?.forEach { consume(it) }
    val rest = state.pending.drop(1)
    fun giveUp(on: HistoryWindow): List<HistoryWindow> {
      check(on in state.incomplete || state.incomplete.size < 4096) { "History coverage budget exhausted" }
      return (state.incomplete + on).distinct()
    }
    state = when {
      // Too many bytes at once: smaller pages first, then smaller spans.
      events == null && window.limit > 16 -> state.copy(pending = listOf(window.copy(limit = window.limit / 4)) + rest)
      events == null && window.until > window.since -> {
        val middle = window.since + (window.until - window.since) / 2
        state.copy(pending = listOf(window.copy(since = middle + 1), window.copy(until = middle)) + rest)
      }
      events == null -> state.copy(pending = rest, incomplete = giveUp(window))
      events.size < minOf(FULL_ANSWER, window.limit) -> state.copy(pending = rest)
      else -> {
        val oldest = events.minOf(createdAt).coerceIn(window.since, window.until)
        when {
          oldest < window.until -> state.copy(pending = listOf(window.copy(until = oldest)) + rest)
          // One second holds a whole page. Ask for more of it once, then go past it and say so.
          events.size >= window.limit && window.limit < 4096 ->
            state.copy(pending = listOf(window.copy(limit = (window.limit * 4).coerceAtMost(4096))) + rest)
          else -> state.copy(
            pending = (if (window.since < oldest) listOf(HistoryWindow(window.since, oldest - 1)) else emptyList()) + rest,
            incomplete = giveUp(HistoryWindow(oldest, oldest)),
          )
        }
      }
    }
    if (state.pending.isEmpty()) state = state.copy(completedAt = maxOf(state.completedAt, state.startedAt))
    checkpoint(state)
  }
  return state
}
