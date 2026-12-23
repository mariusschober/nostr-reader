package com.reader.app

import android.app.Application
import com.reader.app.sync.SyncWorker
import com.reader.app.nostr.RelayClient
import android.content.Context
import kotlinx.coroutines.launch

open class ReaderApp : Application() {
  /** One transport owner. The instrumentation APK can supply its isolated TLS relay. */
  open val relayClient: RelayClient by lazy { RelayClient() }
  val persistenceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
  val reading by lazy { com.reader.app.data.ReadingSession(persistenceScope,
    java.io.File(filesDir, "pending-selections"),
    com.reader.app.data.HighlightRepository(com.reader.app.data.ReaderDb.get(this))::saveSelection) }
  val articles by lazy { com.reader.app.data.ArticleRepository(com.reader.app.data.ReaderDb.get(this)) }
  val progress by lazy { com.reader.app.data.ProgressWriter(com.reader.app.data.ReaderDb.get(this)) }
  val shares by lazy { com.reader.app.sync.ShareQueue(this) }
  val pictures by lazy { com.reader.app.sync.PictureStore.of(this, com.reader.app.data.ReaderDb.get(this), relayClient) }
  /** The article on screen, whose reading position no other device may move. */
  @Volatile var openArticle: String? = null
  /** What this phone tells its connected devices, and hears from them. */
  val link by lazy {
    val db = com.reader.app.data.ReaderDb.get(this)
    val own = getSharedPreferences("device", MODE_PRIVATE)
    val device = own.getString("id", null) ?: ByteArray(8).also(java.security.SecureRandom()::nextBytes)
      .joinToString("") { "%02x".format(it) }.also { own.edit().putString("id", it).commit() }
    com.reader.app.sync.DeviceLink(db, com.reader.app.sync.LibrarySync(db, device, openArticle = { openArticle }), device,
      android.os.Build.MODEL ?: "Android", packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
      setOfNotNull("pictures-1", "avif".takeIf { android.os.Build.VERSION.SDK_INT >= 31 }, "state-1", com.reader.app.sync.ArticleSender.CAPABILITY),
      articles = com.reader.app.sync.ArticleSender(db,
        unmetered = { com.reader.app.sync.PictureStore.allowed(this, com.reader.app.prefs.PictureLoading.WIFI) },
        picturesAllowed = { com.reader.app.sync.PictureStore.allowed(this) }, picture = pictures::file))
  }
  suspend fun deleteArticle(id: String) {
    progress.discard(id)
    articles.delete(id)
    pictures.drop(id)
  }
  override fun onCreate() {
    super.onCreate()
    startWork()
  }

  protected open fun startWork() {
    reading // recover journaled selections before a reading session is opened
    SyncWorker.schedule(this)
    // Offline URL captures survive restart: re-enqueue durable active work.
    persistenceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
      runCatching { shares.resume() }
      runCatching { com.reader.app.capture.CaptureWorker.rescheduleActive(this@ReaderApp) }
    }
  }
}

fun Context.readerRelayClient(): RelayClient = (applicationContext as ReaderApp).relayClient
