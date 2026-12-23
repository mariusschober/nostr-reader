package com.reader.app

/** The app under Robolectric without its start-up work: no scheduled sync, no recovery. */
class LocalReaderApp : ReaderApp() {
  override fun startWork() = Unit
}
