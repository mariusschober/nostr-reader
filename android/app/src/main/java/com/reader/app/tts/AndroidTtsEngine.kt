package com.reader.app.tts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat

/** Android callbacks are keyed to the exact utterance and delivered on the main thread. */
class AndroidTtsEngine(ctx: Context) : TtsEngine {
  companion object { const val GOOGLE_ENGINE = "com.google.android.tts" }
  private val context = ctx.applicationContext
  private val handler = Handler(Looper.getMainLooper())
  private val audio = context.getSystemService(AudioManager::class.java)
  private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
  private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
    .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
    .setOnAudioFocusChangeListener({ change ->
      when (change) {
        AudioManager.AUDIOFOCUS_LOSS -> onFocusLost?.invoke()
        // Speech under another sound is lost, so it pauses for a navigation prompt too,
        // and keeps its place in the queue to hear when the interruption is over.
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (active != null) {
          keepFocus = true
          try { onFocusLost?.invoke() } finally { keepFocus = false }
          interrupted = true
        }
        AudioManager.AUDIOFOCUS_GAIN -> if (interrupted) { interrupted = false; onFocusReturned?.invoke() }
      }
    }, handler).build()
  private var tts: TextToSpeech? = null
  override val voiceRequiresNetwork: Boolean? get() = tts?.voice?.isNetworkConnectionRequired
  override var onReady: (() -> Unit)? = null
  private var ready = false
  private var failed = false
  private data class Request(
    val id: String, val text: String, val speed: Float, val start: () -> Unit,
    val done: () -> Unit, val range: (Int, Int) -> Unit, val error: (String) -> Unit,
  )
  private var active: Request? = null
  private var keepFocus = false
  /** Paused by another sound, not by the listener. Any stop or start of theirs ends it. */
  private var interrupted = false
  var onFocusReturned: (() -> Unit)? = null
  var onFocusLost: (() -> Unit)? = null
  override var supportsRangeCallback = false
    private set
  private val noisy = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) { if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onFocusLost?.invoke() }
  }

  init {
    ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    val googleAvailable = context.packageManager.queryIntentServices(
      Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(GOOGLE_ENGINE), 0).isNotEmpty()
    if (!googleAvailable) failed = true
    else tts = TextToSpeech(context, { status ->
      handler.post {
        ready = status == TextToSpeech.SUCCESS; failed = !ready
        onReady?.invoke()
        active?.let { if (ready) submit(it) else { active = null; it.error("Google speech is unavailable. Open speech settings to enable it.") } }
      }
    }, GOOGLE_ENGINE)
    tts?.setAudioAttributes(attributes)
    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(id: String?) = current(id) { it.start() }
      override fun onDone(id: String?) = current(id) { active = null; it.done(); if (active == null) audio.abandonAudioFocusRequest(focus) }
      override fun onError(id: String?) = current(id) { active = null; audio.abandonAudioFocusRequest(focus); it.error("Speech could not continue") }
      override fun onRangeStart(id: String?, start: Int, end: Int, frame: Int) = current(id) {
        supportsRangeCallback = true; it.range(start, end)
      }
    })
  }

  private fun current(id: String?, action: (Request) -> Unit) {
    handler.post { active?.takeIf { it.id == id }?.let(action) }
  }

  override fun speak(utteranceId: String, text: String, speed: Float, onStart: () -> Unit, onDone: () -> Unit, onRange: (Int, Int) -> Unit, onError: (String) -> Unit) {
    val request = Request(utteranceId, text, speed, onStart, onDone, onRange, onError)
    active = request
    if (failed) { active = null; onError("Google speech is unavailable. Open speech settings to enable it.") }
    else if (ready) submit(request)
  }

  private fun submit(request: Request) {
    if (active?.id != request.id) return
    val engine = tts ?: return
    interrupted = false
    if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
      active = null; request.error("Audio is in use. Try Listen again."); return
    }
    // Keep the system engine's configured voice/language; the UI locale is not a speech preference.
    engine.setSpeechRate(request.speed.coerceIn(.75f, 2.5f))
    if (engine.speak(request.text, TextToSpeech.QUEUE_FLUSH, Bundle(), request.id) != TextToSpeech.SUCCESS) {
      active = null; audio.abandonAudioFocusRequest(focus); request.error("Google speech is unavailable. Open speech settings to enable it.")
    }
  }

  override fun stop() {
    active = null
    runCatching { tts?.stop() }
    if (keepFocus) return
    interrupted = false
    audio.abandonAudioFocusRequest(focus)
  }
  override fun setSpeed(speed: Float) { runCatching { tts?.setSpeechRate(speed.coerceIn(.75f, 2.5f)) } }
  override fun shutdown() {
    stop(); runCatching { context.unregisterReceiver(noisy) }; runCatching { tts?.shutdown() }
    tts = null
  }
}
