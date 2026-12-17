package com.reader.app.tts

import android.content.Context
import android.content.Intent
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.lang.ref.WeakReference

/** Keeps TTS alive with screen off + lock-screen/headphone controls. */
@androidx.annotation.OptIn(UnstableApi::class)
class TtsPlaybackService : MediaSessionService() {
  private var session: MediaSession? = null
  private var player: TtsMediaPlayer? = null

  override fun onCreate() {
    super.onCreate()
    val ttsPlayer = TtsMediaPlayer(mainLooper)
    player = ttsPlayer
    activePlayer = WeakReference(ttsPlayer)
    pendingController?.get()?.let { ttsPlayer.attach(it) }
    session = MediaSession.Builder(this, ttsPlayer).build()
  }

  override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

  override fun onDestroy() {
    activePlayer = null
    player?.release()
    session?.release()
    super.onDestroy()
  }

  companion object {
    @Volatile private var pendingController: WeakReference<TtsController>? = null
    @Volatile private var activePlayer: WeakReference<TtsMediaPlayer>? = null

    fun attach(context: Context, controller: TtsController) {
      pendingController = WeakReference(controller)
      activePlayer?.get()?.attach(controller)
      runCatching { context.startService(Intent(context, TtsPlaybackService::class.java)) }
    }

    fun detach(context: Context) {
      pendingController = null
      runCatching { context.stopService(Intent(context, TtsPlaybackService::class.java)) }
    }
  }
}
