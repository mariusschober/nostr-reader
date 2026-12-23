package com.reader.app.sync

import android.content.Context
import com.reader.app.readerRelayClient
import android.util.Log
import androidx.work.*
import androidx.room.withTransaction
import com.reader.app.core.ReaderCore
import com.reader.app.data.ChannelEntity
import com.reader.app.data.ReaderDb
import com.reader.app.nostr.NostrEvent
import com.reader.app.nostr.RelayClient
import com.reader.app.nostr.PairingProtocol
import com.reader.app.nostr.READER_RELAY_WRITE_QUORUM
import com.reader.app.nostr.WRAP_KIND
import com.reader.app.security.ChannelKeyLostException
import com.reader.app.security.KeystoreWrap
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit

/**
 * The channel's private key, or null when this run has to do without it. Only a key that can never be
 * opened again ends the pairing. A key store that fails once, as Android's does after an update or
 * under load, is asked again at the next sync: revoking then would destroy a working connection.
 */
internal suspend fun openActiveChannelKeyOrRevoke(
  db: ReaderDb,
  keys: KeystoreWrap,
  channel: ChannelEntity,
  nowMillis: Long = System.currentTimeMillis(),
): ByteArray? {
  try {
    keys.openChannelKey(channel.channelId)?.let { return it }
  } catch (_: ChannelKeyLostException) { // gone for good
  } catch (error: CancellationException) { throw error
  } catch (_: Exception) { return null }
  db.channels().revoke(channel.channelId, nowMillis)
  runCatching { keys.deleteChannelKey(channel.channelId) }
  return null
}

private const val ACK_MAX_BACKOFF_MILLIS = 6L * 60L * 60L * 1000L

internal fun acceptedAckRelays(rawJson: String, configuredRelays: List<String>): LinkedHashSet<String> {
  val stored = runCatching {
    Json.parseToJsonElement(rawJson).jsonArray.map { it.jsonPrimitive.content }.toSet()
  }.getOrDefault(emptySet())
  return configuredRelays.filterTo(linkedSetOf()) { it in stored }
}

internal fun ackRetryDelayMillis(attempt: Int, transferId: String): Long {
  val exponent = (attempt.coerceAtLeast(1) - 1).coerceAtMost(16)
  val base = (60_000L * (1L shl exponent)).coerceAtMost(ACK_MAX_BACKOFF_MILLIS)
  val jitterPercent = 80 + ((transferId.takeLast(2).toIntOrNull(16) ?: 20) % 41)
  return (base * jitterPercent / 100L).coerceAtMost(ACK_MAX_BACKOFF_MILLIS)
}

internal fun syncNeedsRetry(pairingPending: Boolean, ackPending: Boolean): Boolean =
  pairingPending || ackPending

// The sockets deliver asynchronously. Close both queues only after the workers
// have stopped, including on channel revocation or a foreground lifecycle change.
internal suspend fun withForegroundQueues(
  workers: suspend CoroutineScope.(Channel<NostrEvent>, Channel<Unit>) -> Unit,
) {
  val events = Channel<NostrEvent>(64)
  val acknowledgments = Channel<Unit>(Channel.CONFLATED)
  try {
    coroutineScope { workers(events, acknowledgments) }
  } finally {
    events.cancel()
    acknowledgments.cancel()
  }
}

/** Which relays one sync asks: all, all that were not read for a while, or two in turn. */
enum class SyncReach { ALL, OPENED, ROTATING }

/** Reads what is new, assembles articles and sends receipts. No permanent socket. */
class ReaderSyncSession(private val applicationContext: Context) {
  companion object {
    private val syncMutex = Mutex()
    @Volatile private var lastCapturePurge = 0L
  }
  suspend fun runOnce(reach: SyncReach = SyncReach.ALL): Boolean = syncMutex.withLock {
    val db = ReaderDb.get(applicationContext)
    val keys = KeystoreWrap(applicationContext)
    val relays = applicationContext.readerRelayClient()
    var healthyConnections = 0
    var failedConnections = 0
    suspend fun recordHealth(error: String?) {
      val previous = db.syncHealth().get()
      val now = System.currentTimeMillis()
      db.syncHealth().put(com.reader.app.data.SyncHealthEntity(
        checkedAt = now, successfulAt = if (healthyConnections > 0 && error == null) now else previous?.successfulAt,
        healthyRelays = healthyConnections, failedRelays = failedConnections,
        pendingTransfers = db.syncHealth().pendingTransfers(), pendingReceipts = db.syncHealth().pendingReceipts(), error = error,
      ))
    }
    return@withLock try {
      db.chunks().purgeExpired(System.currentTimeMillis())
      db.manifests().purgeExpired(System.currentTimeMillis() / 1000)
      db.ackIntents().purgeExpired(System.currentTimeMillis() / 1000)
      db.processedEvents().purgeExpired(System.currentTimeMillis() / 1000)
      // Terminal URL-capture history is bounded (daily at most); active
      // requests and all documents are never touched by the purge.
      val now = System.currentTimeMillis()
      if (now - lastCapturePurge >= 24L * 60L * 60L * 1000L) {
        lastCapturePurge = now
        com.reader.app.capture.CaptureRepository(db).purgeHistory(now)
      }
      val pairingRetryNeeded = PairingCoordinator(applicationContext, db, keys, relays).processDue()
      for (id in db.links().superseded()) { db.channels().revoke(id, System.currentTimeMillis()); runCatching { keys.deleteChannelKey(id) } }
      val channels = db.channels().active()
      Log.i("NostrReaderSync", "activeChannels=${channels.size}")
      val app = applicationContext as com.reader.app.ReaderApp
      app.link.tidy()
      app.pictures.tidy()
      val tm = TransferManager(db, link = app.link)
      val ackDispatcher = AckDispatcher(db, tm, relays)
      var ackRetryNeeded = false
      var receiveFailed = false
      var coverageIncomplete = false
      var receivedArticle = false
      for (ch in channels) {
        val seckey = openActiveChannelKeyOrRevoke(db, keys, ch)
        if (seckey == null) {
          Log.w("NostrReaderSync", "channel=${ch.channelId.take(8)} key=unavailable_repair_required")
          continue
        }
        val receiverPubkey = ch.receiverPubkey
        val relayList = try { validatedChannelRelays(ch, seckey) } catch (_: Exception) {
          receiveFailed = true
          continue
        }
        Log.i("NostrReaderSync", "channel=${ch.channelId.take(8)} relays=${relayList.size}")
        coroutineScope {
          val lease = ChannelLease.acquire(ch, kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!)
          try {
            lease.check(db)
            val ackSignals = Channel<Unit>(Channel.CONFLATED)
            val acknowledger = launch(Dispatchers.IO) {
              for (signal in ackSignals) {
                if (ackDispatcher.dispatch(ch, seckey, relayList, lease)) ackRetryNeeded = true
              }
            }
            ackSignals.trySend(Unit) // resume intents from a previous process
            val scanner = RelayScanner(db, relays, tm, ch, seckey, lease) { receivedArticle = true; ackSignals.trySend(Unit) }
            val result = scanRelays(relayList, reach, scanner::coverage, { db.syncHealth().lastStagedAt() }, scan = scanner::scan)
            healthyConnections += result.read
            failedConnections += result.failed
            if (!result.enough) receiveFailed = true
            if (result.incomplete) coverageIncomplete = true
            ackSignals.close()
            acknowledger.join()
            // After reading: what this phone has to say already takes the news into account.
            if (app.link.dispatch(ch, seckey, relayList, { lease.check(db) }, relays::handOver)) ackRetryNeeded = true
          } finally { lease.close() }
        }
      }
      if (PictureStore.allowed(applicationContext)) app.pictures.fetchDue()
      // An article that came through one connection goes on through the others.
      if (channels.size > 1 && channels.any { db.links().peer(it.channelId)?.app == true }) {
        if (tellDevices(app)) ackRetryNeeded = true
        if (receivedArticle) TellDevicesWorker.scheduleSettled(applicationContext)
      }
      // Incomplete history coverage (budget-limited, not failed) is health
      // info, not a transport failure: it resumes on the next periodic run
      // without busy-looping retry. Only transport/ACK failures retry now.
      val healthMessage = when {
        receiveFailed -> "Some relay connections or incoming transfers could not be completed. Reader will retry."
        coverageIncomplete -> "History coverage is incomplete and will resume on the next sync."
        else -> null
      }
      recordHealth(healthMessage)
      syncNeedsRetry(pairingRetryNeeded, ackRetryNeeded) || receiveFailed
    } catch (error: CancellationException) {
      throw error
    } catch (e: Exception) {
      runCatching { recordHealth("Sync could not finish. Reader will retry.") }
      true
    }
  }

  /**
   * Live foreground sync: holds persistent streaming WebSocket subscriptions for all active channels
   * until cancelled, and catches up on the past once. The streams open first, so that nothing falls
   * between the two. Reconnects on drop and reacts to channel pair/revoke changes.
   */
  suspend fun streamForeground() = coroutineScope {
    val db = ReaderDb.get(applicationContext)
    val keys = KeystoreWrap(applicationContext)
    val relays = applicationContext.readerRelayClient()
    launch(Dispatchers.IO) { runOnce(SyncReach.OPENED) }
    kotlinx.coroutines.flow.flow {
      var lastSignature: List<Pair<String, String>>? = null
      db.channels().observeActive().collect { list ->
        val sig = list.map { it.channelId to it.relaysJson }
        if (sig != lastSignature) {
          lastSignature = sig
          emit(list)
        }
      }
    }.collectLatest { channels ->
        if (channels.isEmpty()) return@collectLatest
        coroutineScope {
          val app = applicationContext as com.reader.app.ReaderApp
          val tm = TransferManager(db, link = app.link)
          val ackDispatcher = AckDispatcher(db, tm, relays)
          for (ch in channels) {
            val seckey = openActiveChannelKeyOrRevoke(db, keys, ch) ?: continue
            val relayList = runCatching { validatedChannelRelays(ch, seckey) }.getOrNull() ?: continue
            launch(Dispatchers.IO) {
              val lease = ChannelLease.acquire(ch, kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!)
              try {
                lease.check(db)
                withForegroundQueues { intakeQueue, ackSignals ->
                  val heard = Channel<Unit>(Channel.CONFLATED)
                  launch(Dispatchers.IO) {
                    for (signal in heard) {
                      runCatching { app.link.dispatch(ch, seckey, relayList, { lease.check(db) }, relays::handOver) }
                      runCatching { if (PictureStore.allowed(applicationContext)) app.pictures.fetchDue() }
                    }
                  }.invokeOnCompletion { heard.cancel() }
                  launch(Dispatchers.IO) {
                    for (signal in ackSignals) {
                      runCatching { ackDispatcher.dispatch(ch, seckey, relayList, lease) }
                    }
                  }
                  val consumer = launch(Dispatchers.IO) {
                    for (ev in intakeQueue) {
                      try {
                        val intake = tm.ingestForSync(ev, ch.channelId, ch.trustedSenderPubkey, seckey, { heard.trySend(Unit) }) { lease.check(db) }
                        if (intake != null) {
                          ackSignals.trySend(Unit)
                          if (channels.size > 1) { TellDevicesWorker.schedule(applicationContext); TellDevicesWorker.scheduleSettled(applicationContext) }
                        }
                      } catch (error: CancellationException) { throw error }
                      catch (_: Exception) { }
                    }
                  }
                  consumer.invokeOnCompletion { intakeQueue.cancel() }
                  val scanner = RelayScanner(db, relays, tm, ch, seckey, lease) { ackSignals.trySend(Unit) }
                  for (url in relayList) launch(Dispatchers.IO) {
                    var backoffMs = 5_000L
                    var firstConnection = true
                    while (true) {
                      var openedAt = 0L
                      val catchUp = Channel<Unit>(Channel.CONFLATED)
                      val gap = launch { for (signal in catchUp) runCatching { scanner.scan(url) } }
                      try {
                        lease.check(db)
                        relays.stream(url, ch.receiverPubkey, System.currentTimeMillis() / 1000 - HistoryCoverage.BACKDATED_SECS,
                          listOf(WRAP_KIND), seckey, onOpen = {
                            openedAt = System.currentTimeMillis()
                            // After a break this relay may hold what was sent meanwhile. A short break is
                            // left to the other relays and to the next check.
                            if (!firstConnection) catchUp.trySend(Unit)
                            firstConnection = false
                          }) { event ->
                          // On the socket's own thread: a full queue slows the relay down instead of losing the event.
                          runBlocking { intakeQueue.send(event) }
                        }
                      } catch (error: CancellationException) { throw error }
                      catch (_: Exception) { }
                      finally { catchUp.close(); gap.cancel() }
                      if (openedAt > 0 && System.currentTimeMillis() - openedAt >= STABLE_CONNECTION_MILLIS) backoffMs = 5_000L
                      kotlinx.coroutines.delay(backoffMs)
                      backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                    }
                  }
                }
              } finally {
                lease.close()
              }
            }
          }
        }
      }
  }

}

/** Reads one relay of one channel from where its last complete scan began. */
private class RelayScanner(
  private val db: ReaderDb, private val relays: RelayClient, private val manager: TransferManager,
  private val channel: ChannelEntity, private val seckey: ByteArray, private val lease: ChannelLease,
  private val onReceipt: () -> Unit,
) {
  suspend fun coverage(url: String): HistoryCoverage? =
    db.historyCoverage().get(channel.channelId, url)?.let { runCatching { json.decodeFromString<HistoryCoverage>(it.stateJson) }.getOrNull() }

  private suspend fun save(url: String, state: HistoryCoverage) = db.withTransaction {
    lease.check(db)
    db.historyCoverage().put(com.reader.app.data.HistoryCoverageEntity(channel.channelId, url, json.encodeToString(state)))
  }

  suspend fun scan(url: String): HistoryCoverage {
    lease.check(db)
    val old = coverage(url)
    var state = HistoryCoverage.plan(old, System.currentTimeMillis() / 1000)
    save(url, state) // also when the relay then fails: the next check starts with another one
    state = pages(url, state)
    // An interrupted scan only covers the time before it began.
    if (old != null && old.pending.isNotEmpty() && state.pending.isEmpty()) {
      state = pages(url, HistoryCoverage.plan(state, System.currentTimeMillis() / 1000))
    }
    return state
  }

  private suspend fun pages(url: String, state: HistoryCoverage) = scanHistory(state,
    createdAt = NostrEvent::createdAt,
    query = { window ->
      lease.check(db)
      runInterruptible(Dispatchers.IO) {
        relays.subscribe(url, channel.receiverPubkey, window.since, listOf(WRAP_KIND), 20, seckey, window.until, window.limit)
      }
    },
    consume = { event ->
      // A refused message counts as read. Storage failure or cancellation leaves the page unread;
      // a message there is no room for is passed over.
      try {
        if (manager.ingestForSync(event, channel.channelId, channel.trustedSenderPubkey, seckey) { lease.check(db) } != null) onReceipt()
      } catch (error: CancellationException) { throw error }
      catch (error: java.io.IOException) { throw error }
      catch (_: IllegalArgumentException) { }
    },
    checkpoint = { save(url, it) })

  private companion object { val json = Json { ignoreUnknownKeys = true } }
}

private const val STABLE_CONNECTION_MILLIS = 60_000L

internal data class ScanResult(val read: Int, val failed: Int, val enough: Boolean, val incomplete: Boolean)

/**
 * Read all relays, or two of them. Another one takes the place of a relay that fails, and while an
 * article is incomplete the rest are asked for its missing pieces. Every relay gets its turn at
 * least once a day.
 */
internal suspend fun scanRelays(
  relays: List<String>, reach: SyncReach,
  coverage: suspend (String) -> HistoryCoverage?,
  lastStagedAt: suspend () -> Long?,
  nowSecs: Long = System.currentTimeMillis() / 1000,
  scan: suspend (String) -> HistoryCoverage,
): ScanResult = coroutineScope {
  val known = relays.associateWith { coverage(it) }
  val order = relays.sortedBy { known[it]?.attemptedAt ?: 0 }
  val needed = minOf(READER_RELAY_WRITE_QUORUM, relays.size)
  val waiting = ArrayDeque(order)
  var read = 0
  var failed = 0
  var incomplete = false
  suspend fun ask(batch: List<String>) {
    waiting.removeAll(batch.toSet())
    batch.map { url -> async {
      try { scan(url) } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
    } }.awaitAll().forEach { state ->
      if (state == null) failed++ else {
        read++
        if (state.pending.isNotEmpty() || state.incomplete.isNotEmpty() || state.skippedSince != null) incomplete = true
      }
    }
  }
  if (reach == SyncReach.ALL) ask(order)
  else {
    val patience = if (reach == SyncReach.OPENED) 1_800 else 86_400
    ask(order.filterIndexed { index, url -> index < needed || nowSecs - (known[url]?.attemptedAt ?: 0) >= patience })
    while (read < needed && waiting.isNotEmpty()) ask(waiting.take(needed - read))
    val staged = lastStagedAt()
    if (staged != null) ask(waiting.filter { (known[it]?.completedAt ?: 0) * 1000 < staged })
  }
  ScanResult(read, failed, read >= needed, incomplete)
}

/** Only what this phone has to say, without looking for anything new. */
internal suspend fun tellDevices(app: com.reader.app.ReaderApp): Boolean {
  val db = ReaderDb.get(app)
  val keys = KeystoreWrap(app)
  var waiting = false
  for (channel in db.channels().active()) {
    if (db.links().peer(channel.channelId)?.can("state-1") != true) continue
    val key = openActiveChannelKeyOrRevoke(db, keys, channel) ?: continue
    val relays = runCatching { validatedChannelRelays(channel, key) }.getOrNull() ?: continue
    coroutineScope {
      val lease = ChannelLease.acquire(channel, kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!)
      try { if (app.link.dispatch(channel, key, relays, { lease.check(db) }, app.relayClient::handOver)) waiting = true } finally { lease.close() }
    }
  }
  return waiting
}

private suspend fun RelayClient.handOver(url: String, event: NostrEvent, key: ByteArray): Handover =
  Handover.of(runInterruptible(Dispatchers.IO) { publishDetailed(url, event, 10, key) })

/** Runs shortly after the reader leaves the app. */
class TellDevicesWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
  override suspend fun doWork(): Result {
    val waiting = try { tellDevices(applicationContext as com.reader.app.ReaderApp) } catch (error: CancellationException) { throw error } catch (_: Exception) { true }
    return if (waiting && runAttemptCount < 4) Result.retry() else Result.success()
  }

  companion object {
    fun schedule(ctx: Context) = enqueue(ctx, "reader-tell", 20)
    /** Once more when an article from Chrome may go on to another phone. */
    fun scheduleSettled(ctx: Context) = enqueue(ctx, "reader-tell-settled", ArticleSender.SETTLE_MILLIS / 1000 + 30)

    private fun enqueue(ctx: Context, name: String, seconds: Long) = WorkManager.getInstance(ctx).enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE,
      OneTimeWorkRequestBuilder<TellDevicesWorker>().setInitialDelay(seconds, TimeUnit.SECONDS)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
  }
}

/** The library for another phone, which can take many minutes. Only without a data limit. */
class SendLibraryWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
  override suspend fun doWork(): Result {
    val until = System.currentTimeMillis() + 8 * 60_000
    val links = ReaderDb.get(applicationContext).links()
    var silent = 0
    while (System.currentTimeMillis() < until) {
      val waiting = try { tellDevices(applicationContext as com.reader.app.ReaderApp) } catch (error: CancellationException) { throw error } catch (_: Exception) { true }
      if (!waiting) {
        val left = links.waitingLibrary()
        if (left == 0 || silent == 3) return Result.success()
        // The rest waits for receipts. If the other phone is off, the regular checks go on with it.
        kotlinx.coroutines.delay(40_000)
        ReaderSyncSession(applicationContext).runOnce(SyncReach.ROTATING)
        if (links.waitingLibrary() == left) silent++ else silent = 0
        continue
      }
      // Relays take a limited number of messages a minute from one address.
      kotlinx.coroutines.delay(20_000)
    }
    return if (runAttemptCount < 20) Result.retry() else Result.success()
  }

  companion object {
    fun schedule(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork("reader-library", ExistingWorkPolicy.REPLACE,
      OneTimeWorkRequestBuilder<SendLibraryWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()).build())
  }
}

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
  override suspend fun doWork(): Result {
    val periodic = ONE_TIME !in tags
    // Two schedules overlap on Wi-Fi, and an open app has already looked.
    if (periodic && System.currentTimeMillis() - (ReaderDb.get(applicationContext).syncHealth().get()?.successfulAt ?: 0) < RECENT_MILLIS) return Result.success()
    val retry = ReaderSyncSession(applicationContext).runOnce(if (periodic) SyncReach.ROTATING else SyncReach.ALL)
    return workResult(periodic, retry, runAttemptCount)
  }

  companion object {
    private const val ONE_TIME = "reader-sync-one-time"
    private const val RECENT_MILLIS = 20 * 60_000L
    private const val MAX_ATTEMPTS = 7

    /**
     * Periodic work comes back by itself. Asking for a retry instead pushes it out with a growing
     * delay, up to five hours, which is how background delivery used to stop.
     */
    internal fun workResult(periodic: Boolean, retry: Boolean, attempt: Int): Result =
      if (!periodic && retry && attempt < MAX_ATTEMPTS) Result.retry() else Result.success()

    fun oneTime(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<SyncWorker>().addTag(ONE_TIME)
      .setConstraints(connected(NetworkType.CONNECTED))
      .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
      .build()

    private fun connected(type: NetworkType) = Constraints.Builder().setRequiredNetworkType(type).build()

    /** Hourly on Wi-Fi, every four hours on mobile data. Opening Reader always looks at once. */
    fun schedule(ctx: Context) {
      val work = WorkManager.getInstance(ctx)
      fun every(name: String, hours: Long, type: NetworkType) = work.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE,
        PeriodicWorkRequestBuilder<SyncWorker>(hours, TimeUnit.HOURS).setConstraints(connected(type)).build())
      every("reader-sync", 1, NetworkType.UNMETERED)
      every("reader-sync-mobile", 4, NetworkType.CONNECTED)
    }
  }
}
