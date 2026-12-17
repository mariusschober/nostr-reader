package com.reader.app.sync

import android.content.Context
import com.reader.app.readerRelayClient
import android.util.Log
import androidx.work.*
import com.reader.app.core.ReaderCore
import com.reader.app.data.ChannelEntity
import com.reader.app.data.ReaderDb
import com.reader.app.nostr.RelayClient
import com.reader.app.nostr.PairingProtocol
import com.reader.app.nostr.READER_RELAY_WRITE_QUORUM
import com.reader.app.nostr.WRAP_KIND
import com.reader.app.security.KeystoreWrap
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.channels.Channel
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
 * An active database row without its Android-Keystore-wrapped private key can
 * never authenticate or decrypt again. Revoke it immediately instead of
 * leaving the UI in a false "connected" state.
 */
internal suspend fun openActiveChannelKeyOrRevoke(
  db: ReaderDb,
  keys: KeystoreWrap,
  channel: ChannelEntity,
  nowMillis: Long = System.currentTimeMillis(),
): ByteArray? {
  val seckey = runCatching { keys.openChannelKey(channel.channelId) }.getOrNull()
  if (seckey != null) return seckey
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

/** Background poll: rolling 10-day window, dedupe, assemble, ACK. No permanent socket. */
class ReaderSyncSession(private val applicationContext: Context) {
  companion object { private val syncMutex = Mutex() }
  suspend fun runOnce(): Boolean = syncMutex.withLock {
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
      val pairingRetryNeeded = PairingCoordinator(applicationContext, db, keys, relays).processDue()
      val channels = db.channels().active()
      Log.i("NostrReaderSync", "activeChannels=${channels.size}")
      val tm = TransferManager(db)
      val ackDispatcher = AckDispatcher(db, tm, relays)
      var ackRetryNeeded = false
      var receiveFailed = false
      for (ch in channels) {
        val seckey = openActiveChannelKeyOrRevoke(db, keys, ch)
        if (seckey == null) {
          Log.w("NostrReaderSync", "channel=${ch.channelId.take(8)} key=unavailable_repair_required")
          continue
        }
        val receiverPubkey = ch.receiverPubkey
        val relayList = runCatching {
          Json.parseToJsonElement(ch.relaysJson).jsonArray.map { it.jsonPrimitive.content }
        }.getOrDefault(emptyList())
        if (relayList.isEmpty()) { receiveFailed = true; continue }
        // Each connection resolves through guarded, bounded DNS. One failed
        // relay must not veto every healthy relay before any connection opens.
        if (runCatching {
          require(relayList.size in 2..8 && relayList.distinct().size == relayList.size)
          relayList.forEach { require(PairingProtocol.normalizeRelayUrl(it) == it) }
        }.isFailure) {
          receiveFailed = true
          Log.w("NostrReaderSync", "channel=${ch.channelId.take(8)} relayValidation=failed")
          continue
        }
        Log.i("NostrReaderSync", "channel=${ch.channelId.take(8)} relays=${relayList.size}")
        val watermarks = SyncWatermarkStore(applicationContext)
        val nowSecs = System.currentTimeMillis() / 1000
        // Small bounded queue: process while sockets receive, not after the
        // slowest relay's collection window. Producers backpressure individually.
        coroutineScope {
          val intakeQueue = Channel<com.reader.app.nostr.NostrEvent>(16)
          val ackSignals = Channel<Unit>(Channel.CONFLATED)
          val acknowledger = launch(Dispatchers.IO) {
            for (signal in ackSignals) {
              if (ackDispatcher.dispatch(ch, seckey, relayList)) ackRetryNeeded = true
            }
          }
          ackSignals.trySend(Unit) // resume intents from a previous process

          val consumer = launch(Dispatchers.IO) {
            for (ev in intakeQueue) {
              try {
                val intake = tm.ingestForSync(ev, ch.channelId, ch.trustedSenderPubkey, seckey)
                if (intake != null) ackSignals.trySend(Unit)
              } catch (error: CancellationException) { throw error
              } catch (_: java.io.IOException) {
                receiveFailed = true
                Log.w("NostrReaderSync", "local intake capacity or storage unavailable")
              } catch (_: Exception) {
                Log.w("NostrReaderSync", "authenticated intake rejected")
              }
            }
          }
          consumer.invokeOnCompletion { intakeQueue.cancel() }
          try {
            relayList.map { url ->
              async(Dispatchers.IO) {
                try {
                  val since = watermarks.effectiveSince(ch.channelId, url, nowSecs)
                  val complete = runInterruptible {
                    HistoryScanner.scan(
                      since = since,
                      until = nowSecs + 600L,
                      query = { window ->
                        relays.subscribe(
                          url = url,
                          recipientPubkey = receiverPubkey,
                          since = window.since,
                          kinds = listOf(WRAP_KIND),
                          collectSecs = 15,
                          authSeckey = seckey,
                          closeOnEose = true,
                          until = window.until,
                          limit = window.limit,
                        )
                      },
                      onEvent = { event -> runBlocking { intakeQueue.send(event) } },
                    )
                  }
                  if (complete) watermarks.recordSuccess(ch.channelId, url, nowSecs)
                  true
                } catch (error: CancellationException) { throw error
                } catch (_: Exception) { false }
              }
            }.awaitAll().let { results ->
              val okCount = results.count { it }
              healthyConnections += okCount
              failedConnections += results.count { !it }
              val requiredQuorum = minOf(READER_RELAY_WRITE_QUORUM, relayList.size)
              if (okCount < requiredQuorum) receiveFailed = true
            }
          } finally {
            intakeQueue.close()
          }
          consumer.join()
          ackSignals.close()
          acknowledger.join()
        }
      }
      recordHealth(if (receiveFailed) "Some relay connections or incoming transfers could not be completed. Reader will retry." else null)
      syncNeedsRetry(pairingRetryNeeded, ackRetryNeeded) || receiveFailed
    } catch (error: CancellationException) {
      throw error
    } catch (e: Exception) {
      runCatching { recordHealth("Sync could not finish. Reader will retry.") }
      true
    }
  }

  /**
   * Live foreground sync: runs one immediate catch-up, then holds persistent
   * streaming WebSocket subscriptions for all active channels until cancelled.
   * Automatically reconnects on drop and reacts to channel pair/revoke changes.
   */
  suspend fun streamForeground() {
    val db = ReaderDb.get(applicationContext)
    val keys = KeystoreWrap(applicationContext)
    val relays = applicationContext.readerRelayClient()
    runOnce()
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
          val tm = TransferManager(db)
          val ackDispatcher = AckDispatcher(db, tm, relays)
          for (ch in channels) {
            val seckey = openActiveChannelKeyOrRevoke(db, keys, ch) ?: continue
            val relayList = runCatching {
              Json.parseToJsonElement(ch.relaysJson).jsonArray.map { it.jsonPrimitive.content }
            }.getOrDefault(emptyList())
            if (runCatching {
              require(relayList.size in 2..8 && relayList.distinct().size == relayList.size)
              relayList.forEach { require(PairingProtocol.normalizeRelayUrl(it) == it) }
            }.isFailure) continue

            val intakeQueue = Channel<com.reader.app.nostr.NostrEvent>(32)
            val ackSignals = Channel<Unit>(Channel.CONFLATED)
            launch(Dispatchers.IO) {
              for (signal in ackSignals) {
                runCatching { ackDispatcher.dispatch(ch, seckey, relayList) }
              }
            }
            launch(Dispatchers.IO) {
              for (ev in intakeQueue) {
                try {
                  val intake = tm.ingestForSync(ev, ch.channelId, ch.trustedSenderPubkey, seckey)
                  if (intake != null) ackSignals.trySend(Unit)
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { }
              }
            }
            for (url in relayList) {
              launch(Dispatchers.IO) {
                var backoffMs = 5_000L
                while (true) {
                  val since = (System.currentTimeMillis() / 1000) - 172800L
                  try {
                    relays.stream(url, ch.receiverPubkey, since, listOf(WRAP_KIND), seckey) { event ->
                      intakeQueue.trySend(event)
                    }
                    backoffMs = 5_000L
                  } catch (error: CancellationException) { throw error }
                  catch (_: Exception) {
                    kotlinx.coroutines.delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                  }
                }
              }
            }
          }
        }
      }
  }

}

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
  override suspend fun doWork(): Result =
    if (ReaderSyncSession(applicationContext).runOnce()) Result.retry() else Result.success()

  companion object {
    private fun connectedConstraint(): Constraints =
      Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun schedule(ctx: Context) {
      val req = PeriodicWorkRequestBuilder<SyncWorker>(30, TimeUnit.MINUTES)
        .setConstraints(connectedConstraint())
        .build()
      WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("reader-sync", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** Opening Reader is an explicit opportunity to catch up immediately. */
    fun runNow(ctx: Context) {
      val req = OneTimeWorkRequestBuilder<SyncWorker>()
        .setConstraints(connectedConstraint())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
        .build()
      WorkManager.getInstance(ctx).enqueueUniqueWork("reader-sync-now", ExistingWorkPolicy.KEEP, req)
    }
  }
}
