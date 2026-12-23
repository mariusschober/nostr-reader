package com.reader.app.nostr

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Name lookups with a time limit. The platform may ignore interruption, so every host has at most
 * one lookup running, whoever waits for it, and there are more threads than a sync has relays:
 * a name server that hangs for one host never holds up another, or a link shared to Reader.
 */
internal class NameLookup(
  private val waitMillis: Long = 3_000,
  private val keepMillis: Long = 60_000,
  private val now: () -> Long = { System.nanoTime() / 1_000_000 },
  private val resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) {
  private class Entry(val answer: CompletableFuture<Array<InetAddress>>) { @Volatile var doneAt: Long? = null }

  private val executor = ThreadPoolExecutor(THREADS, THREADS, 20, TimeUnit.SECONDS, LinkedBlockingQueue(64)) { runnable ->
    Thread(runnable, "reader-relay-dns").apply { isDaemon = true }
  }.apply { allowCoreThreadTimeOut(true) }
  private val entries = HashMap<String, Entry>()

  fun lookup(hostname: String): Array<InetAddress> {
    val entry = synchronized(entries) {
      entries.values.removeAll { it.doneAt?.let { done -> now() - done >= keepMillis } == true }
      entries.getOrPut(hostname) { start(hostname) }
    }
    return try { entry.answer.get(waitMillis, TimeUnit.MILLISECONDS).clone() }
    catch (error: InterruptedException) { Thread.currentThread().interrupt(); throw error }
    catch (_: TimeoutException) { throw UnknownHostException("relay DNS lookup timed out") }
    catch (_: Exception) { throw UnknownHostException("relay DNS lookup failed") }
  }

  private fun start(hostname: String): Entry {
    val entry = Entry(CompletableFuture())
    try {
      executor.execute {
        val result = runCatching { resolve(hostname) }
        synchronized(entries) {
          // Only good answers are kept; a failure is asked again next time.
          if (result.getOrNull()?.isNotEmpty() == true) entry.doneAt = now()
          else if (entries[hostname] === entry) entries.remove(hostname)
        }
        result.fold({ entry.answer.complete(it) }, { entry.answer.completeExceptionally(it) })
      }
    } catch (_: RejectedExecutionException) { throw UnknownHostException("relay DNS capacity exceeded") }
    return entry
  }

  private companion object { const val THREADS = 12 }
}

internal object RelayDns {
  private val names = NameLookup()
  fun lookup(hostname: String): Array<InetAddress> = names.lookup(hostname)
}
