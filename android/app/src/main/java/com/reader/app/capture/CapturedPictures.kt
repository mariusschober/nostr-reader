package com.reader.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import androidx.work.*
import com.reader.app.ReaderApp
import com.reader.app.data.ReaderDb
import com.reader.app.nostr.Reader3
import com.reader.app.prefs.PictureLoading
import com.reader.app.prefs.Prefs
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Makes a picture as small as a phone can show without loss that a reader would notice. */
object PhonePicture {
  class Small(val width: Int, val height: Int, val data: ByteArray)
  private const val WIDTH = 960
  private const val HEIGHT = 4000

  /** Null for something that is no picture, or too small to be more than decoration. */
  fun compress(data: ByteArray): Small? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
    val width = bounds.outWidth; val height = bounds.outHeight
    if (width < 64 || height < 64 || width.toLong() * height < 12_000 || width.toLong() * height > 120_000_000) return null
    val scale = minOf(1f, WIDTH.toFloat() / width, HEIGHT.toFloat() / height)
    val target = (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    val picture = decode(data, target.first, target.second) ?: return null
    try {
      val out = ByteArrayOutputStream()
      @Suppress("DEPRECATION")
      val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
      // Drawings and screenshots with transparency suffer first.
      if (!picture.compress(format, if (picture.hasAlpha()) 75 else 58, out)) return null
      return Small(picture.width, picture.height, out.toByteArray())
    } finally { picture.recycle() }
  }

  private fun decode(data: ByteArray, width: Int, height: Int): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ ->
      // The decoder already turns a photo the way the camera was held, so its sides may be swapped.
      val swapped = (info.size.width > info.size.height) != (width > height) && info.size.width != info.size.height
      decoder.setTargetSize(if (swapped) height else width, if (swapped) width else height)
      decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    } else {
      val options = BitmapFactory.Options()
      BitmapFactory.Options().also { it.inJustDecodeBounds = true; BitmapFactory.decodeByteArray(data, 0, data.size, it); options.inSampleSize = (it.outWidth / width).coerceAtLeast(1).takeHighestOneBit() }
      BitmapFactory.decodeByteArray(data, 0, data.size, options)?.let { Bitmap.createScaledBitmap(it, width, height, true) }
    }
  }.getOrNull()
}

/** Fetches the pictures of a page this phone saved, when the reader's setting allows it. */
class CapturedPicturesWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    val id = inputData.getString(DOCUMENT) ?: return Result.success()
    val app = applicationContext as ReaderApp
    val db = ReaderDb.get(app)
    if (Prefs(app).load().pictures == PictureLoading.NEVER) return Result.success()
    val text = db.documents().byId(id)?.canonicalMarkdown ?: return Result.success()
    val stored = db.pictures().of(id).filter { it.stored }.mapTo(HashSet()) { it.src }
    val fetcher = CaptureFetcher.forPictures()
    var again = false
    for (address in Reader3.pictureAddresses(text)) {
      val src = Reader3.pictureKey(address)
      if (src in stored) continue
      try {
        val small = fetcher.fetch(address).let { withContext(Dispatchers.Default) { PhonePicture.compress(it.htmlBytes) } } ?: continue
        if (!db.documents().exists(id)) return Result.success()
        app.pictures.keep(id, src, "image/webp", small.width, small.height, small.data)
      } catch (error: CancellationException) { throw error }
      catch (error: CaptureException) { if (error.retryable) again = true }
      catch (_: Exception) { }
    }
    return if (again && runAttemptCount < 3) Result.retry() else Result.success()
  }

  companion object {
    private const val DOCUMENT = "documentId"
    suspend fun schedule(context: Context, documentId: String) {
      val network = when (Prefs(context).load().pictures) {
        PictureLoading.NEVER -> return
        PictureLoading.WIFI -> NetworkType.UNMETERED
        PictureLoading.ALWAYS -> NetworkType.CONNECTED
      }
      WorkManager.getInstance(context).enqueueUniqueWork("pictures/$documentId", ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<CapturedPicturesWorker>().setInputData(workDataOf(DOCUMENT to documentId))
          .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
          .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build())
    }
  }
}
