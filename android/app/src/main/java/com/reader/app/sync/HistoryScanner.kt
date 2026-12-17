package com.reader.app.sync

import android.content.Context
import com.reader.app.core.ReaderCore
import com.reader.app.nostr.NostrEvent

/**
 * Persists per-(channel, relay) confirmed EOSE watermarks so recurring catch-up
 * scans skip already-covered days while preserving a 2-day NIP-59 jitter overlap.
 */
class SyncWatermarkStore(context: Context) {
  private val prefs = context.applicationContext.getSharedPreferences("reader_sync_watermarks", Context.MODE_PRIVATE)

  private fun key(channelId: String, relayUrl: String): String = "wm_${channelId}_${relayUrl.hashCode()}"

  fun effectiveSince(channelId: String, relayUrl: String, nowSecs: Long = System.currentTimeMillis() / 1000): Long {
    val floor = ReaderCore.syncSince(nowSecs)
    val stored = prefs.getLong(key(channelId, relayUrl), -1L)
    if (stored <= 0L) return floor
    // Shift back 2 days + 5 min to cover NIP-59 randomized outer timestamps.
    return maxOf(floor, stored - 172_800L - 300L)
  }

  fun recordSuccess(channelId: String, relayUrl: String, confirmedAtSecs: Long) {
    prefs.edit().putLong(key(channelId, relayUrl), confirmedAtSecs).apply()
  }
}

/**
 * Binary-subdivision history scanner mirroring chrome/src/nostr/history-scan.ts.
 * Prevents silent event loss when a high-volume user hits a relay's per-REQ cap.
 */
object HistoryScanner {
  data class Window(val since: Long, val until: Long, val limit: Int = 256)

  fun scan(
    since: Long,
    until: Long,
    maxSteps: Int = 8,
    subdivisionThreshold: Int = 64,
    query: (Window) -> List<NostrEvent>,
    onEvent: (NostrEvent) -> Unit,
  ): Boolean {
    val pending = ArrayDeque<Window>()
    pending.add(Window(since, until, 256))
    val seen = HashSet<String>()
    var steps = 0
    while (pending.isNotEmpty() && steps < maxSteps) {
      val window = pending.removeFirst()
      steps++
      val events = query(window)
      for (ev in events) {
        if (seen.add(ev.id)) onEvent(ev)
      }
      if (events.size >= subdivisionThreshold && window.until > window.since) {
        val mid = window.since + (window.until - window.since) / 2L
        pending.addFirst(Window(window.since, mid, 256))
        pending.addFirst(Window(mid + 1L, window.until, 256))
      }
    }
    return pending.isEmpty()
  }
}
