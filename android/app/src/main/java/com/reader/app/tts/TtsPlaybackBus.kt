package com.reader.app.tts

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * One publisher (the playback service) and independent observers (UI, media
 * session). Process-wide so the reader can render a now-playing row before a
 * MediaController connection completes and across Activity recreation.
 */
object TtsPlaybackBus {
  private val _state = MutableStateFlow(TtsPlaybackState())
  val state: StateFlow<TtsPlaybackState> = _state.asStateFlow()

  /** Without the spoken position, which changes with every word. */
  val transport: kotlinx.coroutines.flow.Flow<TtsPlaybackState> =
    _state.map { it.copy(cursor = null, index = 0, total = 0) }.distinctUntilChanged()

  /** With the sentence number, for the player itself. */
  val sentences: kotlinx.coroutines.flow.Flow<TtsPlaybackState> = _state.map { it.copy(cursor = null) }.distinctUntilChanged()

  /** Only the service publishes; observers never write. */
  fun publish(value: TtsPlaybackState) { _state.value = value }
}

